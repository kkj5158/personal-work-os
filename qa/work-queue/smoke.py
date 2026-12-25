
"""Verify the same synthetic job before and after starting TEAM in the isolated lab."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import time
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen
from uuid import uuid4

ROOT = "/api/workflow/work-queue"
ORBIT = "/api/orbit/work-queue/v1"


class Lab:
    def __init__(self, origin):
        url = urlsplit(origin)
        if url.scheme != "http" or url.hostname != "127.0.0.1" or url.path or url.query or url.fragment:
            raise ValueError("Use only the loopback fixture")
        self.origin = origin

    def fetch(self, path, data=None, status=200):
        request = Request(self.origin + path, data=json.dumps(data).encode() if data is not None else None,
                          headers={"Content-Type": "application/json"})
        try:
            with urlopen(request, timeout=15) as response:
                assert response.status == status
                return json.load(response)
        except HTTPError as why:
            assert why.code == status, (status, why.code)
            return json.load(why)

    def observe(self, data, status=200):
        result = self.fetch(ORBIT + "/observe", data, status)
        return result["data"] if status == 200 else result

    def receipt(self, request):
        return self.fetch(ORBIT + "/operation?" + urlencode({"requestId": request}))["data"]


def offline(lab, receipt_file):
    assert lab.fetch(ROOT + "/mode")["enabled"]
    assert lab.fetch(ROOT + "/status") == {"online": False, "receipts": []}
    assert lab.fetch(ROOT + "/relay", {"operation": "BOARD"}, 503)["code"] == "DESKTOP_OFFLINE"
    initial = {"requestId": str(uuid4()), "phase": "START", "explicitRegistration": True,
               "title": "합성 작업큐 검증", "fact": "최초 접수"}
    assert lab.observe({**initial, "explicitRegistration": False}, 400)["code"] == "EXPLICIT_REGISTRATION_REQUIRED"
    lab.observe(initial)  # Deliberately discard the normal response.
    recovered = lab.receipt(initial["requestId"])
    assert recovered["status"] == "PENDING"
    with ThreadPoolExecutor(max_workers=8) as pool:
        replies = list(pool.map(lambda _: lab.observe(initial), range(12)))
    for field in ("goalId", "displayId", "eventId", "sequence"):
        assert all(reply[field] == recovered[field] for reply in replies)
    assert lab.observe({**initial, "title": "다른 본문"}, 409)["code"] == "REQUEST_CONFLICT"
    request = str(uuid4())
    next_event = lab.observe({"requestId": request, "goalId": recovered["displayId"],
                             "phase": "PROGRESS", "fact": "오프라인 후속 보고",
                             "changes": [{"name": "합성 항목", "state": "OPEN"}]})
    assert next_event["sequence"] == 2 and next_event["status"] == "PENDING"
    result = {"goalId": recovered["goalId"], "displayId": recovered["displayId"], "requestId": request}
    with receipt_file.open("x", encoding="utf-8") as stream:
        json.dump(result, stream)
    print("Offline fixture: one permanent ID, two accepted events, twelve duplicate requests")


def online(lab, receipt_file):
    fixture = json.loads(receipt_file.read_text(encoding="utf-8"))
    until = time.monotonic() + 80
    while lab.receipt(fixture["requestId"])["status"] != "APPLIED":
        if time.monotonic() >= until:
            raise TimeoutError("TEAM did not apply the follow-up event")
        time.sleep(1)
    board = lab.fetch(ROOT + "/relay", {"operation": "BOARD"})
    matching = [card for card in board if card["goalId"] == fixture["goalId"]]
    assert len(matching) == 1 and matching[0]["displayId"] == fixture["displayId"]
    detail = lab.fetch(ROOT + "/relay", {"operation": "DETAIL", "goalId": fixture["goalId"]})
    assert len(detail["history"]) == 2
    assert len(detail["checklist"]) == 1
    print("Online fixture: one card, original display ID, two history entries, one checklist item")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("stage", choices=("offline", "online"))
    parser.add_argument("--origin", default="http://127.0.0.1:18881")
    parser.add_argument("--receipts", required=True, type=Path)
    params = parser.parse_args()
    stage = offline if params.stage == "offline" else online
    stage(Lab(params.origin), params.receipts)
