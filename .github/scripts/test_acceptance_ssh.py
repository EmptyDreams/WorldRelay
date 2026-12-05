import shlex
import tempfile
import unittest
from pathlib import Path
from subprocess import CompletedProcess
from unittest.mock import patch

from acceptance_ssh import RsyncFixture


class RsyncFixtureTest(unittest.TestCase):
    def ticket(self):
        return {"hostPublicKey": "ssh-ed25519 test-key", "privateKey": "test private key",
                "rsyncCommand": {"host": "127.0.0.1", "port": 2222, "user": "runner",
                                 "arguments": ["-rt", "--checksum", "--no-whole-file", "--delete-delay", "--partial",
                                               "--timeout=60", "--stats", "--exclude=/world/session.lock", "-e", "{ssh}",
                                               "--", "./", "runner@127.0.0.1:./"]}}

    def fixture(self, root):
        with patch("acceptance_ssh.executable", side_effect=lambda name: name):
            return RsyncFixture(root, "runner", 2222, "ssh-ed25519 test-key", "rrsync")

    def test_upload_pins_host_and_removes_temporary_identity(self):
        with tempfile.TemporaryDirectory(prefix="ssh acceptance ") as temporary:
            root = Path(temporary)
            fixture = self.fixture(root)

            def run(command, *, cwd, **_):
                self.assertEqual(cwd, root)
                self.assertEqual(command[-2:], ["./", "runner@127.0.0.1:./"])
                ssh = shlex.split(command[command.index("-e") + 1])
                config = Path(ssh[2])
                self.assertIn("StrictHostKeyChecking yes", config.read_text(encoding="utf-8"))
                self.assertEqual((config.parent / "known_hosts").read_text(encoding="ascii"),
                                 "[127.0.0.1]:2222 ssh-ed25519 test-key\n")
                self.assertEqual((config.parent / "key").read_text(encoding="ascii"), "test private key")
                return CompletedProcess(command, 0, stderr="")

            with patch("acceptance_ssh.subprocess.run", side_effect=run) as execute:
                fixture.transfer(self.ticket(), root, upload=True)
                execute.assert_called_once()
            self.assertEqual(list(root.iterdir()), [])

    def test_invalid_ticket_never_starts_rsync(self):
        with tempfile.TemporaryDirectory() as temporary, patch("acceptance_ssh.subprocess.run") as execute:
            root = Path(temporary)
            fixture = self.fixture(root)
            ticket = self.ticket()
            ticket["rsyncCommand"]["port"] += 1
            with self.assertRaisesRegex(RuntimeError, "isolated SSH fixture"):
                fixture.transfer(ticket, root, upload=True)
            ticket = self.ticket()
            ticket["hostPublicKey"] = "ssh-ed25519 other-key"
            with self.assertRaisesRegex(RuntimeError, "fixture's host key"):
                fixture.transfer(ticket, root, upload=True)
            with self.assertRaisesRegex(RuntimeError, "transfer direction"):
                fixture.transfer(self.ticket(), root, upload=False)
            execute.assert_not_called()
