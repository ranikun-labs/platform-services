#!/usr/bin/env python3
"""Explicit single-account document-hub erasure primitive; no handler or CLI.

The caller must independently verify and fix the approved account and withdrawal time.
Provisioning, permissions, deployment and invocation require separate authorization.
"""
import re
import time

import dev_ai_account_erasure as erase


def erase_approved_account(target, account, withdrawn_at, *, now=None):
    """Erase only the supplied account's hub rows, guarding every write atomically.

    Returns DONE or ALREADY_DONE. Errors stop immediately; retry with the same
    approved inputs after investigating the cause. This function never scans.
    """
    if not isinstance(account, str) or not erase.UUID_RE.fullmatch(account):
        raise ValueError("INVALID_ACCOUNT")
    if type(withdrawn_at) is not int or withdrawn_at <= 0 or withdrawn_at + erase.DAY > (time.time() if now is None else now):
        raise ValueError("INVALID_WITHDRAWAL_TIME")
    status = erase.read_status(target, account)
    erase.require_closed(status)
    if status["withdrawn_at"] != withdrawn_at:
        raise ValueError("WITHDRAWAL_MISMATCH")

    def guard():
        return erase.status_guard(target, account, status, exact_withdrawn_at=True)

    def inspect():
        found = erase.read_document_hub(target, account)
        if found.unknown:
            raise ValueError("UNKNOWN_HUB_ROWS")
        seen = set()
        valid_pks = {"ACCT#" + account, *(f"RL#{account}#{kind}" for kind in erase.HUB_REQUEST_KINDS)}
        for kind, item in found.rows:
            pk, sk = erase.text(item, "pk"), erase.text(item, "sk")
            if (pk not in valid_pks or kind not in erase.HUB_ROWS or not isinstance(sk, str)
                    or not re.fullmatch(erase.HUB_ROWS[kind], sk)
                    or (kind == "RL") != pk.startswith("RL#")
                    or erase.text(item, "type") != kind or erase.epoch(item, "schemaVersion") != erase.HUB_SCHEMA_VERSION
                    or (pk, sk) in seen):
                raise ValueError("INVALID_HUB_ROW")
            seen.add((pk, sk))
        return found

    found = inspect()
    if found.usage_status == "CLOSED" and not found.rows:
        return "ALREADY_DONE"
    if found.usage_status != "CLOSED":
        erase.close_document_hub(target, account, status, exact_withdrawn_at=True)
    for attempt in range(erase.HUB_ERASE_ROUNDS + 1):
        found = inspect()
        if found.usage_status != "CLOSED":
            raise ValueError("HUB_NOT_CLOSED")
        if not found.rows:
            return "DONE"
        if attempt == erase.HUB_ERASE_ROUNDS:
            raise ValueError("HUB_ROWS_REMAIN")
        for kind, item in found.rows:
            closed = {"ConditionCheck": {"TableName": target.tables["hub"],
                "Key": {"pk": {"S": "ACCT#" + account}, "sk": {"S": "USAGE"}},
                "ConditionExpression": "#t = :usage AND #s = :closed AND #v = :schema",
                "ExpressionAttributeNames": {"#t": "type", "#s": "status", "#v": "schemaVersion"},
                "ExpressionAttributeValues": {":usage": {"S": "USAGE"}, ":closed": {"S": "CLOSED"}, ":schema": {"N": str(erase.HUB_SCHEMA_VERSION)}}}}
            delete = {"Delete": {"TableName": target.tables["hub"], "Key": {"pk": item["pk"], "sk": item["sk"]},
                "ConditionExpression": "#t = :kind AND #v = :schema",
                "ExpressionAttributeNames": {"#t": "type", "#v": "schemaVersion"},
                "ExpressionAttributeValues": {":kind": {"S": kind}, ":schema": {"N": str(erase.HUB_SCHEMA_VERSION)}}}}
            erase.transact(target, guard(), [closed, delete])
