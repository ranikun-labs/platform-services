#!/usr/bin/env python3
"""Self-test for scripts/dev_ai_withdrawal_package.sh (RPL-633).

Builds the withdrawal check ZIP from a temporary git repository (no AWS, no network) and checks that two builds from
the same commit give the same SHA-256, even from a different clone and after the source files' mtimes changed.
Also checks the ZIP contents, the manifest keys and digests, the refusals (dirty input, existing output) and that the
manifest carries no account number, ARN or bucket name.
Run from the repository root: python3 -I scripts/test-dev-ai-withdrawal-package.py
"""
import base64
import hashlib
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BUILDER = "scripts/dev_ai_withdrawal_package.sh"
FILES = ["dev_ai_account_erasure.py", "dev_ai_withdrawal_deadline_check.py"]
MANIFEST_KEYS = {"head_sha", "package_zip", "package_sha256", "package_source_code_hash", "package_bytes"}
SOURCE_KEYS = {f"source_sha256_{name}" for name in FILES}

failures = []


def check(condition, message):
    if not condition:
        failures.append(message)


def env():
    base = dict(os.environ)
    base.update(GIT_AUTHOR_NAME="t", GIT_AUTHOR_EMAIL="t@example.invalid",
                GIT_COMMITTER_NAME="t", GIT_COMMITTER_EMAIL="t@example.invalid",
                TZ="Asia/Seoul", LANG="ko_KR.UTF-8")
    return base


def git(repo, *args):
    result = subprocess.run(["git", "-C", str(repo), *args], capture_output=True, text=True, check=False, env=env())
    if result.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)} failed: {result.stderr}")
    return result.stdout.strip()


def git_blob(repo, name):
    """Committed bytes of scripts/<name> at HEAD (not stripped: the exact blob)."""
    result = subprocess.run(["git", "-C", str(repo), "show", f"HEAD:scripts/{name}"],
                            capture_output=True, check=False, env=env())
    if result.returncode != 0:
        raise RuntimeError(f"git show failed for {name}")
    return result.stdout


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def build(repo, out, manifest):
    """Run the builder inside `repo` (it reads that repo's HEAD). Returns (returncode, stdout, stderr)."""
    result = subprocess.run(["bash", str(Path(repo) / BUILDER), "--out", str(out), "--manifest", str(manifest)],
                            capture_output=True, text=True, check=False, env=env(), cwd=str(repo))
    return result.returncode, result.stdout, result.stderr


def make_source_repo(tmp):
    repo = Path(tmp) / "src"
    (repo / "scripts").mkdir(parents=True)
    shutil.copy(ROOT / BUILDER, repo / BUILDER)
    for name in FILES:
        shutil.copy(ROOT / "scripts" / name, repo / "scripts" / name)
    git(repo, "init", "-q", "-b", "dev")
    git(repo, "add", "scripts")
    git(repo, "commit", "-q", "-m", "source")
    return repo


def parse_manifest(path):
    entries = {}
    counts = {}
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        key, _, value = line.partition("=")
        counts[key] = counts.get(key, 0) + 1
        entries[key] = value
    return entries, counts


def main():
    with tempfile.TemporaryDirectory() as tmp:
        repo = make_source_repo(tmp)
        head = git(repo, "rev-parse", "HEAD")
        out_a, man_a = Path(tmp, "a.zip"), Path(tmp, "a.txt")
        rc, stdout, stderr = build(repo, out_a, man_a)
        check(rc == 0, f"first build must succeed, rc={rc}, stderr={stderr.strip()}")
        if rc != 0:
            return report()

        # Second build: a different clone (different path) of the same commit.
        clone = Path(tmp) / "clone"
        subprocess.run(["git", "clone", "-q", str(repo), str(clone)], check=True, env=env())
        out_b, man_b = Path(tmp, "b.zip"), Path(tmp, "b.txt")
        rc_b, _, stderr_b = build(clone, out_b, man_b)
        check(rc_b == 0, f"second build (clone) must succeed, stderr={stderr_b.strip()}")

        # Third build: same repo after touching the source files to other mtimes.
        for name in FILES:
            os.utime(repo / "scripts" / name, (1_000_000_000, 1_000_000_000))
        out_c, man_c = Path(tmp, "c.zip"), Path(tmp, "c.txt")
        rc_c, _, stderr_c = build(repo, out_c, man_c)
        check(rc_c == 0, f"third build (touched mtimes) must succeed, stderr={stderr_c.strip()}")

        digests = {sha256(p) for p in (out_a, out_b, out_c) if p.exists()}
        check(len(digests) == 1, f"the same commit must give one SHA-256, got {sorted(digests)}")
        check(out_a.stat().st_size == out_b.stat().st_size == out_c.stat().st_size,
              "the same commit must give the same ZIP size")

        # ZIP contents: exactly the two files, flat, equal to the committed blobs.
        with zipfile.ZipFile(out_a) as archive:
            names = [info.filename for info in archive.infolist()]
            check(names == sorted(FILES), f"ZIP must hold exactly the two files, got {names}")
            for name in FILES:
                check(archive.read(name) == git_blob(repo, name), f"{name} in ZIP must equal the committed file")
                check(archive.getinfo(name).date_time == (1980, 1, 1, 0, 0, 0),
                      f"{name} must have the fixed zip timestamp")

        # Manifest: each key once, values match the ZIP and the commit.
        entries, counts = parse_manifest(man_a)
        check(set(entries) == MANIFEST_KEYS | SOURCE_KEYS, f"manifest keys differ: {sorted(entries)}")
        check(all(count == 1 for count in counts.values()), f"each manifest key must appear once: {counts}")
        check(entries.get("head_sha") == head, "manifest head_sha must be the source commit")
        check(entries.get("package_zip") == out_a.name, "manifest package_zip must be the ZIP file name")
        check(entries.get("package_sha256") == sha256(out_a), "manifest package_sha256 must match the ZIP")
        check(entries.get("package_bytes") == str(out_a.stat().st_size), "manifest package_bytes must match the ZIP")
        expected_hash = base64.b64encode(bytes.fromhex(sha256(out_a))).decode()
        check(entries.get("package_source_code_hash") == expected_hash,
              "manifest package_source_code_hash must be the base64 SHA-256 of the ZIP")
        check(re.fullmatch(r"[A-Za-z0-9+/]{43}=", entries.get("package_source_code_hash", "")) is not None,
              "package_source_code_hash must be 44 characters ending in =")
        for name in FILES:
            blob_digest = hashlib.sha256(git_blob(repo, name)).hexdigest()
            check(entries.get(f"source_sha256_{name}") == blob_digest, f"manifest source digest for {name} is wrong")

        # The printed manifest is the saved file.
        check(stdout.strip() == Path(man_a).read_text(encoding="utf-8").strip(),
              "stdout must print exactly the saved manifest after success")

        # No account number, ARN or bucket name in the manifest.
        text = Path(man_a).read_text(encoding="utf-8")
        check(re.search(r"\b\d{12}\b", text) is None, "manifest must not hold a 12-digit account number")
        check("arn:" not in text and "s3://" not in text and "bucket" not in text.lower(),
              "manifest must not hold an ARN or bucket name")

        # Refusal: uncommitted change to a package input stops the build and writes nothing.
        target = repo / "scripts" / FILES[0]
        target.write_text(target.read_text(encoding="utf-8") + "\n# local edit\n", encoding="utf-8")
        out_d, man_d = Path(tmp, "d.zip"), Path(tmp, "d.txt")
        rc_d, _, _ = build(repo, out_d, man_d)
        check(rc_d != 0, "a dirty package input must stop the build")
        check(not out_d.exists() and not man_d.exists(), "a refused build must write no ZIP and no manifest")
        git(repo, "checkout", "--", f"scripts/{FILES[0]}")

        # Refusal: existing output file is never overwritten.
        rc_e, _, _ = build(repo, out_a, Path(tmp, "e.txt"))
        check(rc_e != 0, "an existing --out file must stop the build")

    return report()


def report():
    if failures:
        for message in failures:
            print(f"FAIL: {message}", file=sys.stderr)
        return 1
    print("PASS: withdrawal check package is reproducible (same SHA-256 from clone and touched mtimes), manifest and refusals")
    return 0


if __name__ == "__main__":
    sys.exit(main())
