"""Isolated OpenSSH and rsync fixture for Linux release acceptance."""

import json
import os
import shlex
import shutil
import socket
import subprocess
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path


def executable(name):
    path = shutil.which(name) or shutil.which(f"/usr/sbin/{name}")
    if path is None:
        raise RuntimeError(f"Release acceptance requires {name}")
    return path


class RsyncFixture:
    def __init__(self, directory, user, port, host_key, rrsync):
        self.directory = directory
        self.user = user
        self.port = port
        self.host_key = host_key
        self.ssh = executable("ssh")
        self.rsync = executable("rsync")
        self.properties = {"ssh.public-host": "127.0.0.1", "ssh.public-port": port,
                           "ssh.transfer-user": user, "ssh.rrsync-command": rrsync,
                           "ssh.host-public-key-file": str(directory / "host.pub")}

    def transfer(self, ticket, payload, *, upload):
        command = ticket["rsyncCommand"]
        if (command["host"], command["port"], command["user"]) != ("127.0.0.1", self.port, self.user):
            raise RuntimeError("Transfer ticket did not target the isolated SSH fixture")
        if ticket["hostPublicKey"].split()[:2] != self.host_key.split()[:2]:
            raise RuntimeError("Transfer ticket did not contain the fixture's host key")
        remote = f"{self.user}@127.0.0.1:./"
        template = ["-rt", "--checksum", "--no-whole-file", "--delete-delay", "--partial", "--timeout=60",
                    "--stats", "--exclude=/world/session.lock", "-e", "{ssh}", "--"]
        template += ["./", remote] if upload else [remote, "./"]
        if command["arguments"] != template:
            raise RuntimeError("Unexpected rsync arguments or transfer direction")
        with tempfile.TemporaryDirectory(dir=self.directory, prefix="identity-") as temporary:
            secrets = Path(temporary)
            identity, known_hosts, config = (secrets / name for name in ("key", "known_hosts", "ssh.conf"))
            identity.write_text(ticket["privateKey"], encoding="ascii")
            identity.chmod(0o600)
            known_hosts.write_text(f"[127.0.0.1]:{self.port} {self.host_key}\n", encoding="ascii")
            config.write_text("Host *\n  BatchMode yes\n  IdentitiesOnly yes\n  IdentityAgent none\n"
                              "  StrictHostKeyChecking yes\n  UpdateHostKeys no\n  ConnectTimeout 10\n"
                              "  GlobalKnownHostsFile /dev/null\n"
                              f"  UserKnownHostsFile {json.dumps(str(known_hosts), ensure_ascii=False)}\n"
                              f"  IdentityFile {json.dumps(str(identity), ensure_ascii=False)}\n", encoding="utf-8")
            transport = shlex.join([self.ssh, "-F", str(config), "-p", str(self.port)])
            arguments = [transport if item == "{ssh}" else item for item in template]
            result = subprocess.run([self.rsync, *arguments], cwd=payload, timeout=90, stdin=subprocess.DEVNULL,
                                    stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, encoding="utf-8", errors="replace")
            if result.returncode != 0:
                raise RuntimeError(f"rsync {'upload' if upload else 'download'} failed: {result.stderr.strip()}")


@contextmanager
def ssh_daemon(sshd, config, pid_file, port, log):
    supervisor = [executable("sudo"), "-n", "--", executable("start-stop-daemon")]
    instance = ["--pidfile", str(pid_file), "--exec", sshd]
    log.touch()
    try:
        subprocess.run([*supervisor, "--start", "--background", "--output", str(log), *instance,
                        "--", "-D", "-e", "-f", str(config)],
                       check=True, timeout=10, stdin=subprocess.DEVNULL)
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if pid_file.is_file():
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=0.5):
                        break
                except OSError:
                    pass
            time.sleep(0.05)
        else:
            raise RuntimeError(f"Isolated SSH daemon did not start; see {log}")
        yield
    finally:
        # Stop the root-owned listener identified by its private PID file, even if startup or the workload failed.
        try:
            subprocess.run([*supervisor, "--stop", "--oknodo", "--retry", "TERM/5/KILL/5", *instance],
                           check=True, timeout=15, stdin=subprocess.DEVNULL)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as failure:
            raise RuntimeError(f"Isolated SSH daemon did not shut down; see {log}") from failure


@contextmanager
def running_ssh(root):
    import pwd

    user = pwd.getpwuid(os.getuid()).pw_name
    if os.getuid() == 0:
        raise RuntimeError("Release acceptance must run as the non-root transfer user")
    sshd, rrsync = executable("sshd"), executable("rrsync")
    with tempfile.TemporaryDirectory(dir=root, prefix="ssh-") as temporary:
        directory = Path(temporary)
        host = directory / "host"
        subprocess.run([executable("ssh-keygen"), "-q", "-t", "ed25519", "-N", "", "-f", str(host)],
                       check=True, timeout=15, stdin=subprocess.DEVNULL)
        host_key = host.with_suffix(".pub").read_text(encoding="ascii").strip()
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            port = probe.getsockname()[1]
        fixture = RsyncFixture(directory, user, port, host_key, rrsync)
        keys = root / "home/.ssh/authorized_keys"
        keys.parent.mkdir(parents=True, mode=0o700)
        keys.parent.parent.chmod(0o700)
        config = directory / "sshd.conf"
        pid_file = directory / "sshd.pid"
        config.write_text(f"ListenAddress 127.0.0.1\nPort {port}\nAllowUsers {user}\n"
                          f"HostKey {json.dumps(str(host), ensure_ascii=False)}\n"
                          f"AuthorizedKeysFile {json.dumps(str(keys), ensure_ascii=False)}\n"
                          f"PidFile {json.dumps(str(pid_file), ensure_ascii=False)}\n"
                          "PermitRootLogin no\nUsePAM yes\nPasswordAuthentication no\nKbdInteractiveAuthentication no\n"
                          "AuthenticationMethods publickey\nDisableForwarding yes\nPermitTTY no\nStrictModes no\n",
                          encoding="utf-8")
        # The runner account can be password-locked. PAM runs in the isolated daemon without changing that account.
        with ssh_daemon(sshd, config, pid_file, port, root / "sshd.log"):
            yield fixture
