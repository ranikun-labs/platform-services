#!/usr/bin/env python3
"""RPL-536 Phase 2 실측 스크립트 (Owner·운영 세션 실행용, 읽기+POC 함수 설정 변경만).

대상은 dev-platform-core-poc 하나뿐이다. 다른 함수 이름이면 즉시 중단한다.
4개 구성(1024/2048MB × SnapStart OFF/ON)마다:
  - 설정 반영 → 버전 게시 → (ON) OptimizationStatus=On 확인
  - Cold/Restore 표본 N회: 매번 새 버전을 게시해 실행 환경을 새로 만든다
  - Warm 표본 M회: 같은 버전 연속 호출
  - REPORT 로그 줄에서 Init/Restore/Duration/Billed/Max Memory 를 파싱
결과는 JSON 한 줄씩 stdout 으로 출력한다.

사용: python3 -I measure_snapstart.py --cold 5 --warm 20
"""
import argparse, base64, json, re, time
import boto3

FN = "dev-platform-core-poc"
REGION = "ap-northeast-2"
# 복원 후 실제 PostgreSQL(SELECT 1)·Redis(PING) 조회: POC 함수에만 MANAGEMENT_ENDPOINT_HEALTH_SHOW_COMPONENTS=always 설정
import os
PATHS = os.environ.get("POC_PATHS", "/actuator/health/liveness,/actuator/health/liveness").split(",")

lam = boto3.client("lambda", region_name=REGION)
RE = {k: re.compile(p) for k, p in {
    "duration_ms": r"\tDuration: ([\d.]+) ms",
    "billed_ms": r"Billed Duration: (\d+) ms",
    "max_mem_mb": r"Max Memory Used: (\d+) MB",
    "init_ms": r"Init Duration: ([\d.]+) ms",
    "restore_ms": r"Restore Duration: ([\d.]+) ms",
    "billed_restore_ms": r"Billed Restore Duration: (\d+) ms",
}.items()}


def wait_updated():
    while lam.get_function_configuration(FunctionName=FN)["LastUpdateStatus"] == "InProgress":
        time.sleep(2)


def configure(memory, snapstart, nonce):
    lam.update_function_configuration(
        FunctionName=FN, MemorySize=memory,
        SnapStart={"ApplyOn": "PublishedVersions" if snapstart else "None"},
        # nonce 변경으로 새 실행 환경(= 새 Cold/Restore)을 강제한다. 앱 동작에는 영향 없음.
        Environment={"Variables": {**current_env(), "POC_NONCE": nonce}})
    wait_updated()
    v = lam.publish_version(FunctionName=FN)["Version"]
    while True:
        c = lam.get_function_configuration(FunctionName=FN, Qualifier=v)
        if c["State"] == "Active":
            break
        if c["State"] == "Failed":
            raise SystemExit(f"publish failed: {c.get('StateReason')}")
        time.sleep(3)
    status = c.get("SnapStart", {}).get("OptimizationStatus")
    if snapstart and status != "On":
        raise SystemExit(f"SnapStart not applied on version {v}: {status}")
    return v, status


def current_env():
    e = lam.get_function_configuration(FunctionName=FN).get("Environment", {}).get("Variables", {})
    e.pop("POC_NONCE", None)
    return e


def invoke(version, path):
    event = {"resource": "/{proxy+}", "path": path, "httpMethod": "GET",
             "headers": {"Host": "poc"}, "multiValueHeaders": {"Host": ["poc"]},
             "requestContext": {"stage": "poc", "identity": {"sourceIp": "127.0.0.1"}},
             "isBase64Encoded": False}
    t0 = time.perf_counter()
    r = lam.invoke(FunctionName=FN, Qualifier=version, LogType="Tail",
                   Payload=json.dumps(event).encode())
    client_ms = (time.perf_counter() - t0) * 1000
    log = base64.b64decode(r.get("LogResult", "")).decode(errors="replace")
    body = r["Payload"].read().decode(errors="replace")
    out = {"client_ms": round(client_ms, 1), "fn_error": r.get("FunctionError")}
    for k, rx in RE.items():
        m = rx.search(log)
        out[k] = float(m.group(1)) if m else None
    try:
        out["status"] = json.loads(body).get("statusCode")
        out["body"] = json.loads(body).get("body", "")[:300]
    except ValueError:
        out["status"], out["body"] = None, body[:300]
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cold", type=int, default=5)
    ap.add_argument("--warm", type=int, default=20)
    a = ap.parse_args()
    assert lam.get_function_configuration(FunctionName=FN)["FunctionName"] == FN
    for memory in (1024, 2048):
        for snap in (False, True):
            for i in range(a.cold):
                v, st = configure(memory, snap, f"{memory}-{snap}-{i}-{time.time_ns()}")
                for j, path in enumerate(PATHS):
                    kind = ("restore" if snap else "cold") if j == 0 else "first_after_start"
                    print(json.dumps({"memory": memory, "snapstart": snap, "version": v,
                                      "optimization": st, "sample": kind, "path": path,
                                      **invoke(v, path)}), flush=True)
                if i == a.cold - 1:
                    for _ in range(a.warm):
                        for path in PATHS:
                            print(json.dumps({"memory": memory, "snapstart": snap, "version": v,
                                              "sample": "warm", "path": path,
                                              **invoke(v, path)}), flush=True)


if __name__ == "__main__":
    main()
