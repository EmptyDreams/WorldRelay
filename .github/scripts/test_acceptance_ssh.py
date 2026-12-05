import shlex
import tempfile
import unittest
from pathlib import Path
from subprocess import CalledProcessError, CompletedProcess
from unittest.mock import patch

from acceptance_ssh import RsyncFixture, ssh_daemon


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


class SshDaemonTest(unittest.TestCase):
    def test_stops_only_the_fixture_listener_after_success_or_workload_failure(self):
        for workload_fails in (False, True):
            with self.subTest(workload_fails=workload_fails), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                pid_file, config, log = (root / name for name in ("sshd.pid", "sshd.conf", "sshd.log"))
                match = ["--pidfile", str(pid_file), "--exec", "/usr/sbin/sshd"]

                def run(command, **options):
                    self.assertTrue(options["check"])
                    self.assertEqual(command[:4], ["sudo", "-n", "--", "start-stop-daemon"])
                    if "--start" in command:
                        self.assertEqual(command[4:], ["--start", "--background", "--output", str(log), *match,
                                                       "--", "-D", "-e", "-f", str(config)])
                        pid_file.write_text("1234\n", encoding="ascii")
                    else:
                        self.assertEqual(command[4:], ["--stop", "--oknodo", "--retry", "TERM/5/KILL/5", *match])
                        pid_file.unlink()

                with patch("acceptance_ssh.executable", side_effect=lambda name: name), \
                        patch("acceptance_ssh.subprocess.run", side_effect=run) as execute, \
                        patch("acceptance_ssh.socket.create_connection") as connect:
                    daemon = ssh_daemon("/usr/sbin/sshd", config, pid_file, 2222, log)
                    if workload_fails:
                        with self.assertRaisesRegex(ValueError, "workload failure"), daemon:
                            raise ValueError("workload failure")
                    else:
                        with daemon:
                            self.assertTrue(pid_file.is_file())
                    self.assertEqual(execute.call_count, 2)
                    connect.assert_called_once_with(("127.0.0.1", 2222), timeout=0.5)
                self.assertFalse(pid_file.exists())

    def test_reports_failed_privileged_cleanup(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            pid_file = root / "sshd.pid"
            pid_file.touch()
            with patch("acceptance_ssh.executable", side_effect=lambda name: name), \
                    patch("acceptance_ssh.socket.create_connection"), \
                    patch("acceptance_ssh.subprocess.run", side_effect=[None, CalledProcessError(2, "stop")]):
                with self.assertRaisesRegex(RuntimeError, "SSH daemon did not shut down"):
                    with ssh_daemon("/usr/sbin/sshd", root / "sshd.conf", pid_file, 2222, root / "sshd.log"):
                        pass
