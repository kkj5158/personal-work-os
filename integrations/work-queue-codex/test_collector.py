
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import collector


class PosFixture:
    def __init__(self):
        self.sent = []
        self.fail_once = False

    def deliver(self, body):
        self.sent.append(body.copy())
        if self.fail_once:
            self.fail_once = False
            raise OSError("lost response")
        return {"goalId": body.get("goalId") or "a1100000-0000-4000-8000-000000000001", "status": "PENDING"}


class CollectorTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.pos = PosFixture()
        with patch.dict("os.environ", {"WQ_CODEX_STATE_DIR": self.directory.name}):
            self.db = collector.connect("http://127.0.0.1")
        self.addCleanup(self.db.close)
        self.base = {"session_id": "287a20a7-cb88-469e-8979-f33d126808bc", "turn_id": "turn-a"}

    def event(self, name, **fields):
        return collector.collect(dict(self.base, hook_event_name=name, **fields), self.db, self.pos)

    def test_pre_cutover_sessions_do_not_register(self):
        self.event("SessionStart", source="resume")
        self.event("UserPromptSubmit", prompt="synthetic")
        self.assertFalse(self.pos.sent)

    def test_start_retry_keeps_the_original_request_and_follow_up_keeps_the_id(self):
        self.event("SessionStart", source="startup")
        self.pos.fail_once = True
        self.assertIn("미확인", self.event("UserPromptSubmit", prompt="synthetic")["systemMessage"])
        self.event("UserPromptSubmit", prompt="synthetic")
        self.assertEqual(self.pos.sent[0], self.pos.sent[1])
        self.event("PermissionRequest")
        self.event("PostToolUse", tool_use_id="tool-a", tool_response={"exit_code": 55})
        self.event("Stop", last_assistant_message="WQ-REPORT " + json.dumps(
            {"phase": "RESULT", "fact": "Synthetic work", "evidence": "Synthetic fixture"}))
        self.assertEqual([entry["phase"] for entry in self.pos.sent],
                         ["START", "START", "APPROVAL", "RESUMED", "RECOVERING", "RESULT"])
        self.assertTrue(all(entry["goalId"] == self.pos.sent[-1]["goalId"] for entry in self.pos.sent[2:]))
        self.assertNotIn("synthetic", self.pos.sent[0]["fact"])

    def test_prompt_zip_conflict_quarantines_without_registration(self):
        self.event("SessionStart", source="startup")
        path = Path(self.directory.name) / "handoff.zip"
        zip_goal = "WQ-GOAL=a1100000-0000-4000-8000-000000000001"
        with zipfile.ZipFile(path, "w") as archive:
            archive.writestr("WQ-GOAL.txt", zip_goal + "\n")
        mismatch = "WQ-GOAL=b1100000-0000-4000-8000-000000000001"
        result = self.event("UserPromptSubmit", prompt=mismatch + "\nWQ-ZIP=" + str(path))
        self.assertIn("HANDOFF_CONFLICT", result["systemMessage"])
        self.event("UserPromptSubmit", prompt="plain follow-up")
        self.assertFalse(self.pos.sent)
        self.event("UserPromptSubmit", prompt=zip_goal + "\nWQ-ZIP=" + str(path))
        self.assertEqual(len(self.pos.sent), 1)
        self.assertEqual(self.pos.sent[0]["phase"], "LINK")

    def test_no_implicit_success_or_full_turn_output(self):
        self.event("SessionStart", source="startup")
        self.event("UserPromptSubmit", prompt="synthetic")
        self.event("Stop", last_assistant_message="raw text private")
        self.assertEqual(self.pos.sent[-1]["phase"], "WAIT")
        self.assertNotIn("raw text", json.dumps(self.pos.sent))
        self.assertIsNone(collector.report("no explicit report"))
        with self.assertRaises(collector.Rejected):
            collector.report('WQ-REPORT {"phase":"RESULT","fact":"password: example"}')


if __name__ == "__main__":
    unittest.main()
