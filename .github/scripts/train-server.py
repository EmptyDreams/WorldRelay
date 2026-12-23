"""在独立空目录运行固定的黑盒业务流程，用于 PGO 训练和优化后验收。"""

import argparse
import base64
import hashlib
import importlib.util
import io
import json
import os
import shutil
import struct
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from pathlib import Path

from training_tunnel import CLOSE, DATA, ERROR, HELLO, OPEN, PING, PONG, READY, REGISTERED, Tunnel

spec = importlib.util.spec_from_file_location("smoke_server", Path(__file__).with_name("smoke-server.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)

# 只使用 BMP 字符，保证 UTF-8 与 Java writeUTF 的编码一致。
LIMIT_NAME = "data/" + "存" * 85
LONG_NAME = LIMIT_NAME + "a"
LONG_DIRECTORY = "模" * 86 + "/nested/data.bin"
# 前 16 段各 191 字节，最后一级父目录为 3071 字节，文件因总长度超限才映射。
LONG_PATH = ("路" * 63 + "ab/") * 16 + "state.dat"
MAPPED_FILES = (LONG_NAME, LONG_DIRECTORY, LONG_PATH)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def check_sample_paths():
    require(len(Path(LIMIT_NAME).name.encode()) == 255 and len(Path(LONG_NAME).name.encode()) == 256,
            "Expected 255-byte and 256-byte filenames")
    require(len(Path(LONG_DIRECTORY).parts[0].encode()) > 255, "Expected an oversized directory name")
    require(all(len(part.encode()) <= 255 for part in Path(LONG_PATH).parts)
            and len(Path(LONG_PATH).parent.as_posix().encode()) <= 3072 < len(LONG_PATH.encode()),
            "Only the full file path should exceed the 3072-byte limit")


def disk_path(path):
    # Windows 本机预检需要让 Python 能创建、枚举和清理超过 MAX_PATH 的真实父目录。
    return Path("\\\\?\\" + str(path)) if os.name == "nt" else path


def needs_mapping(name):
    return len(name.encode()) > 3072 or any(len(part.encode()) > 255 for part in name.split("/"))


def payload_file(payload, name):
    if needs_mapping(name):
        return payload / "mapped" / hashlib.sha256(name.encode()).hexdigest()
    return payload / "world" / name


def manifest_bytes(files, directories):
    entries = sorted(directories | files.keys())
    result = bytearray(struct.pack(">II", 0x57525333, len(entries)))
    for path in entries:
        name = path.encode()
        directory = path in directories
        data = b"" if directory else files[path]
        digest = b"" if directory else hashlib.sha256(data).hexdigest().encode()
        result += struct.pack(">H", len(name)) + name
        result += struct.pack(">?QH", directory, len(data), len(digest)) + digest
    return bytes(result)


def write_snapshot(payload, world_id, revision, *, checkpoint=False):
    (payload / "mapped").mkdir(exist_ok=True)
    files = {
        "level.dat": f"synthetic-training-level-{revision}".encode(),
        "data/地图.dat": bytes(range(256)) * (1024 + revision),
        LIMIT_NAME: b"255 bytes",
        "region/r.0.0.mca": bytes(range(255, -1, -1)) * 2048,
        "DIM-1/region/r.0.0.mca": b"nether" * 4096,
        "dimensions/training/moon/data/state.dat": b"mod-persistent-data" * 1024,
        "serverconfig/training.toml": b"enabled=true\n",
        f"playerdata/{world_id}.dat": b"player-inventory-and-attached-data",
        "advancements/progress.json": b'{"training":{"done":true}}',
        "zero.bin": b"",
    }
    # 在线检查点先走普通目录，后续上传在此基础上增加映射文件。
    if not checkpoint:
        files[LONG_NAME] = f"overflow-{revision}".encode()
        files[LONG_DIRECTORY] = b"long directory"
        files[LONG_PATH] = f"deep-{revision}".encode()
    for region in range(1, 5):
        files[f"region/r.{region}.0.mca"] = bytes([region]) * (1024 * 1024)
    for index in range(24):
        files[f"dimensions/training/moon/poi/p.{index}.dat"] = f"fixture-{index}\n".encode()
    if revision == 1:
        files["deleted-next-version.txt"] = b"delete this in the next snapshot"
    directories = {"empty-directory"}
    for name in files:
        directories.update(parent.as_posix() for parent in Path(name).parents if parent != Path("."))
    # 即使所有子文件都映射到了 mapped/，未超限的父目录仍须在 world/ 中存在。
    for name in sorted(directories):
        if not needs_mapping(name):
            (payload / "world" / name).mkdir(parents=True, exist_ok=True)
    for name, data in files.items():
        payload_file(payload, name).write_bytes(data)
    manifest = manifest_bytes(files, directories)
    (payload / "manifest.bin").write_bytes(manifest)
    return hashlib.sha256(manifest).hexdigest()


def verify_snapshot(payload, expected_hash):
    manifest = (payload / "manifest.bin").read_bytes()
    require(hashlib.sha256(manifest).hexdigest() == expected_hash, "Download manifest hash differs")
    stream = io.BytesIO(manifest)
    magic, count = struct.unpack(">II", stream.read(8))
    require(magic == 0x57525333, "Unexpected manifest format")
    expected = {payload / "manifest.bin", payload / "world", payload / "mapped"}
    for _ in range(count):
        length, = struct.unpack(">H", stream.read(2))
        name = stream.read(length).decode()
        directory, size, digest_length = struct.unpack(">?QH", stream.read(11))
        digest = stream.read(digest_length).decode("ascii")
        if directory:
            if not needs_mapping(name):
                expected.add(payload / "world" / name)
            continue
        path = payload_file(payload, name)
        expected.update((path.parent, path))
        data = path.read_bytes()
        require(len(data) == size and hashlib.sha256(data).hexdigest() == digest, f"Download content differs for {name}")
    require(set(payload.rglob("*")) == expected, "Unexpected download entries")


def check_layout(payload, *, checkpoint):
    # 独立核对固定样例的落盘位置，避免生成和验证共用的映射规则同时出错。
    require((payload / "world" / LIMIT_NAME).is_file(), "255-byte name was not preserved")
    expected = set() if checkpoint else {hashlib.sha256(name.encode()).hexdigest() for name in MAPPED_FILES}
    require({entry.name for entry in (payload / "mapped").iterdir()} == expected, "Unexpected mapped-v1 keys")
    if not checkpoint:
        require((payload / "world" / Path(LONG_PATH).parent).is_dir(), "Missing unmapped parent of deep file")


def transfer_request(command):
    # 申请或关闭传输时发送布局，提交和回执查询仍使用原始 manifestHash。
    request = dict(command, layout="mapped-v1")
    request.pop("manifestHash", None)
    return request


class Workload:
    def __init__(self, root):
        self.root = root
        self.users = {}
        self.sequence = 0
        self.requests = {}
        self.scenarios = []
        self.forwarded = 0
        self.metrics_lock = threading.Lock()
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def uid(self):
        self.sequence += 1
        return str(uuid.uuid5(uuid.NAMESPACE_URL, f"worldrelay-pgo/{self.sequence}"))

    def mark(self, label):
        self.scenarios.append(label)
        print(f"Training: {label}", flush=True)

    def call(self, path, body=None, *, admin=False, user="Host", expected=200,
             method=None, raw=None, headers=None, poll=False, code=None):
        port = self.admin if admin else self.api
        request_headers = {"Content-Type": "application/json"}
        if not admin and user is not None:
            request_headers["Authorization"] = self.users.get(user, "Basic invalid")
        request_headers.update(headers or {})
        data = raw if raw is not None else None if body is None else json.dumps(body, ensure_ascii=False).encode()
        query = urllib.request.Request(f"http://127.0.0.1:{port}/api/v1/{path}", data,
                                       request_headers, method=method)
        deadline = time.monotonic() + 45
        while True:
            try:
                response = self.opener.open(query, timeout=15)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                status = response.status
                payload = response.read()
                result = json.loads(payload) if payload else None
                require(response.headers.get("X-Request-Id"), "Missing request ID")
            key = f"{'admin' if admin else 'api'} {query.get_method()} {path} {status}"
            with self.metrics_lock:
                self.requests[key] = self.requests.get(key, 0) + 1
            if status == 202 and poll:
                require(time.monotonic() < deadline, f"Background task timed out: {path}")
                time.sleep(0.01)
                continue
            allowed = (expected,) if isinstance(expected, int) else expected
            require(status in allowed, f"{path}: expected {expected}, got {status}, code={(result or {}).get('code')}")
            if code is not None:
                require(result["code"] == code, f"Unexpected error code for {path}")
            return result

    def action(self, name, body=None, **options):
        return self.call("worlds/" + name, body, **options)

    def register(self, name, *, overwrite=False):
        response = self.call("register", {"username": name, "overwrite": overwrite},
                             admin=True, expected=200 if overwrite else 201)
        self.users[name] = "Basic " + base64.b64encode(f"{name}:{response['token']}".encode()).decode()

    def create(self, name):
        return self.call("worlds", {"name": name}, admin=True, expected=201)["worldId"]

    def acquire(self, world, user="Host", *, extra=None):
        request = {"worldId": world, "deviceId": self.uid(), "requestId": self.uid()}
        request.update(extra or {})
        view = self.action("acquire", request, user=user, expected=201)
        owner = {"worldId": world, "deviceId": request["deviceId"], "sessionId": view["sessionId"], "epoch": view["epoch"]}
        return owner, view, request

    def worlds(self):
        return {world["worldId"]: world for world in self.call("worlds")["worlds"]}

    def transfer_ticket(self, action, command, user):
        ticket = self.action(action, transfer_request(command), user=user, poll=True)
        require(ticket["privateKey"].startswith("-----BEGIN OPENSSH PRIVATE KEY-----"), "Missing temporary SSH key")
        return ticket

    def staged_payload(self, command, user, kind):
        username_hash = hashlib.sha256(user.encode()).hexdigest()
        path = self.root / "data/transfers/.sessions" / username_hash / command["worldId"] / str(command["epoch"])
        path = path / f"{kind}-{command['uploadId']}" / "payload"
        require(path.resolve().is_relative_to(self.root), "Transfer fixture escaped training directory")
        path = disk_path(path)
        require(path.is_dir(), "Transfer preparation did not create payload")
        return path

    def download(self, owner, user, base, expected_hash, *, ssh=None, destination=None):
        command = dict(owner, baseVersion=base, uploadId=self.uid())
        ticket = self.transfer_ticket("download", command, user)
        require(ticket["manifestHash"] == expected_hash, "Download ticket references a different snapshot")
        world = self.root / "data/worlds" / command["worldId"]
        receipt = json.loads((world / "world.json").read_text(encoding="utf-8"))["commits"][-1]
        snapshot = world / "snapshots" / receipt["uploadId"]
        require(receipt["version"] == base and receipt["manifestHash"] == expected_hash, "Wrong download version")
        keys = (self.root / "home/.ssh/authorized_keys").read_text(encoding="utf-8").splitlines()
        grant = next(line for line in keys if line.endswith(" worldrelay-transfer:" + ticket["transferId"]))
        require(" -ro " in grant and str(snapshot) in grant, "Download must be read-only on the committed snapshot")
        if ssh is None:
            payload = disk_path(snapshot)
        else:
            payload = destination
            ssh.transfer(ticket, payload, upload=False)
        verify_snapshot(payload, expected_hash)
        check_layout(payload, checkpoint=False)
        self.action("close-download", transfer_request(command), user=user)
        self.action("close-download", transfer_request(command), user=user)

    def prepare_commit(self, owner, user, base, revision, *, checkpoint=False, corrupt=False, ssh=None, incomplete=False):
        command = dict(owner, baseVersion=base, uploadId=self.uid())
        with tempfile.TemporaryDirectory(dir=disk_path(self.root), prefix="client-") as temporary:
            client_payload = Path(temporary)
            command["manifestHash"] = write_snapshot(client_payload, owner["worldId"], revision, checkpoint=checkpoint)
            status = self.action("checkpoint-status" if checkpoint else "commit-status", command, user=user)
            require(status["version"] is None, "Uncommitted upload has a receipt")
            if not checkpoint:
                self.action("stop", dict(owner, stage="BEGIN"), user=user)
            if incomplete:
                payload_file(client_payload, "level.dat").write_bytes(b"interrupted-upload")
            ticket = self.stage_upload(command, user, client_payload, checkpoint=checkpoint, ssh=ssh)
            if corrupt:
                self.reject_bad_uploads(owner, user, command, ticket)
        return command

    def stage_upload(self, command, user, client_payload, *, checkpoint=False, ssh=None):
        ticket = self.transfer_ticket("checkpoint-upload" if checkpoint else "upload", command, user)
        if ssh is not None:
            ssh.transfer(ticket, client_payload, upload=True)
        else:
            payload = self.staged_payload(command, user, "upload-checkpoint" if checkpoint else "upload")
            # 在服务端铺底的快照上覆盖更新，并同步本版本删除的夹具。
            obsolete = payload_file(payload, "deleted-next-version.txt")
            if obsolete.exists() and not payload_file(client_payload, "deleted-next-version.txt").exists():
                obsolete.unlink()
            shutil.copytree(client_payload, payload, dirs_exist_ok=True)
        return ticket

    def reject_bad_uploads(self, owner, user, command, original_ticket):
        payload = self.staged_payload(command, user, "upload")
        manifest_file = payload / "manifest.bin"
        manifest = manifest_file.read_bytes()
        level = payload_file(payload, "level.dat")
        contents = level.read_bytes()
        self.call("users/disable", {"username": user}, admin=True)
        self.action("heartbeat", owner, user=user, expected=401)
        detail = self.action("detail", {"worldId": owner["worldId"]}, admin=True)
        require(detail["world"]["epoch"] == owner["epoch"], "Disabling user changed ownership")
        self.call("users/enable", {"username": user}, admin=True)
        renewed = self.transfer_ticket("upload", command, user)
        require(renewed["privateKey"] != original_ticket["privateKey"], "Disabled transfer authorization was reused")
        self.action("commit", dict(command, manifestHash="0" * 64), user=user, expected=503, poll=True)
        malformed = b"invalid-manifest-format"
        manifest_file.write_bytes(malformed)
        self.action("commit", dict(command, manifestHash=hashlib.sha256(malformed).hexdigest()),
                    user=user, expected=503, poll=True)
        manifest_file.write_bytes(manifest)
        level.write_bytes(b"corrupted-after-manifest")
        self.action("commit", command, user=user, expected=503, poll=True, code="SNAPSHOT_TRANSFER_FAILED")
        require(self.action("heartbeat", owner, user=user)["phase"] == "COMMITTING", "Failed upload released ownership")
        self.action("acquire", {"worldId": owner["worldId"], "deviceId": self.uid(), "requestId": self.uid()},
                    user="Guest", expected=409)
        level.write_bytes(contents)
        extra = payload_file(payload, "unlisted.bin")
        extra.parent.mkdir(exist_ok=True)
        extra.write_bytes(b"not-in-the-manifest")
        self.action("commit", command, user=user, expected=503, poll=True)
        extra.unlink()

    def publish(self, command, user, *, checkpoint=False):
        action = "checkpoint-commit" if checkpoint else "commit"
        status = "checkpoint-status" if checkpoint else "commit-status"
        result = self.action(action, command, user=user, poll=True)
        base = command["baseVersion"]
        version = 1 if base is None else base + 1
        require(result["version"] == version, "Commit did not publish the next version")
        require(self.action(action, command, user=user, poll=True) == result, "Commit retry differs")
        require(self.action(status, command, user=user)["version"] == version, "Commit receipt missing")
        self.action(status, dict(command, manifestHash="0" * 64), user=user, expected=409)
        phase = "RUNNING" if checkpoint else "FREE"
        require(self.worlds()[command["worldId"]]["status"] == phase, f"Expected {phase} after publication")
        snapshot = self.root / "data/worlds" / command["worldId"] / "snapshots" / command["uploadId"]
        check_layout(disk_path(snapshot), checkpoint=checkpoint)
        return version

    def commit(self, owner, user, base, revision, *, checkpoint=False, corrupt=False, ssh=None):
        command = self.prepare_commit(owner, user, base, revision, checkpoint=checkpoint, corrupt=corrupt, ssh=ssh)
        self.publish(command, user, checkpoint=checkpoint)
        return command

    def abandon(self, world):
        preview = self.action("abandon-preview", {"worldId": world}, admin=True)
        self.action("abandon", preview, admin=True, expected=400, code="ABANDON_CONFIRMATION_REQUIRED")
        confirmed = dict(preview, reason="PGO isolated fixture", confirm=True)
        result = self.action("abandon", confirmed, admin=True)
        require(self.action("abandon", confirmed, admin=True) == result, "Abandonment retry differs")
        return result

    @contextmanager
    def host_tunnel(self, owner, user, base):
        self.action("ready", dict(owner, stage="SAVE_SYNCED", baseVersion=base), user=user)
        grant = self.action("tunnel-ticket", dict(owner, role="host"), user=user)
        with Tunnel(self.mode, self.port, grant) as control:
            control.send(HELLO, "1\n" + grant["ticket"], fragment=self.mode == "wss")
            registration = control.receive(REGISTERED).decode()
            ready = dict(owner, stage="PORT_OPENED", tunnelId=registration)
            require(self.action("ready", ready, user=user)["phase"] == "RUNNING", "Host was not published")
            self.action("ready", ready, user=user)
            require(self.worlds()[owner["worldId"]]["endpoint"]["address"] == owner["worldId"] + ".localhost", "Virtual hostname differs")
            yield control, grant

    @contextmanager
    def join_tunnel(self, control, host_grant, world, username, consent):
        ticket = self.action("tunnel-ticket", {"worldId": world, "role": "join", "allowNewPlayer": consent}, user=username)
        with Tunnel(self.mode, self.port, ticket) as guest, Tunnel(self.mode, self.port, host_grant) as attached:
            guest.send(HELLO, "1\n" + ticket["ticket"])
            token, registered_user, allowed = control.receive(OPEN).decode().split("\n")
            require(registered_user == username and allowed == str(int(consent)), "Guest identity or consent changed")
            attached.send(HELLO, "1\n" + token)
            attached.receive(READY)
            guest.receive(READY)
            yield guest, attached

    def forward(self, peers):
        def send_samples(source, samples):
            for sample in samples:
                source.send(DATA, sample)

        def receive_samples(destination, samples):
            for sample in samples:
                require(destination.receive(DATA) == sample, "Tunnel bytes changed, reordered or crossed streams")
            return sum(map(len, samples))

        with ThreadPoolExecutor(max_workers=2 * len(peers)) as jobs:
            for direction in (0, 1):
                sending, receiving = [], []
                for index, pair in enumerate(peers):
                    pattern = bytes([direction * len(peers) + index]) * 65536
                    samples = [b"", b"x", pattern[:125], pattern[:126], pattern[:4096], pattern[:-1]] + [pattern] * 16
                    sending.append(jobs.submit(send_samples, pair[direction], samples))
                    receiving.append(jobs.submit(receive_samples, pair[1 - direction], samples))
                self.forwarded += sum(job.result(timeout=25) for job in receiving)
                for job in sending:
                    job.result(timeout=25)

    @contextmanager
    def tunnel_flow(self, owner, user, base, *, steady=False, verify=False):
        with self.host_tunnel(owner, user, base) as (control, grant), ExitStack() as connections:
            if self.mode == "wss":
                control.websocket_frame(b"training-control-ping", opcode=9)
            control.send(PING)
            require(control.receive(PONG) == b"", "Invalid tunnel pong")
            if verify:
                for hello in ("1\n" + grant["ticket"], "invalid-hello"):
                    with Tunnel(self.mode, self.port, grant) as rejected:
                        rejected.send(HELLO, hello)
                        require(rejected.receive(ERROR) == b"TUNNEL_REJECTED", "Invalid tunnel registration was accepted")
            guest_user = "Guest" if user == "Host" else "Host"
            guests = (guest_user, "VisitorOne", "VisitorTwo") if steady else (guest_user,)
            peers = [connections.enter_context(self.join_tunnel(control, grant, owner["worldId"], guest, index % 2 == 1))
                     for index, guest in enumerate(guests)]
            self.forward(peers)
            if steady:
                self.steady_host(owner, user, len(peers))
            yield getattr(control, "certificate", None)
            for guest, attached in peers:
                probe = b"after-host-operation"
                guest.send(DATA, probe)
                require(attached.receive(DATA) == probe, "Established guest stopped receiving data")
                self.forwarded += len(probe)
                guest.send(CLOSE)
                attached.receive(CLOSE)
            self.action("heartbeat", dict(owner, playerCount=0), user=user)
        self.mark(self.mode + ": tunnel registration, forwarding and close")

    def steady_host(self, owner, user, player_count):
        policy = self.action("operators", dict(owner, appliedRevision=-1), user=user)
        require(not policy["unchanged"] and "operators" in policy, "Initial operator policy was not sent")
        revision = policy["revision"]
        for index in range(128):
            if index % 8 == 0:
                self.call("ping", expected=204)
            world = self.worlds()[owner["worldId"]]
            require(world["status"] == "RUNNING" and world["endpoint"], "Hosted world is not joinable")
            heartbeat = self.action("heartbeat", dict(owner, playerCount=player_count), user=user)
            require(heartbeat["phase"] == "RUNNING", "Heartbeat did not see a running world")
            policy = self.action("operators", dict(owner, appliedRevision=revision), user=user)
            require(policy["revision"] == revision and policy["unchanged"], "Operator refresh did not reuse the known revision")
        self.mark(self.mode + ": running host heartbeat and operator refresh with connected guests")

    def protocol_errors(self):
        # 验证身份、HTTP 路由、JSON、体积限制和管理接口隔离的常见拒绝路径。
        self.call("worlds", user=None, expected=401)
        self.call("worlds", user="unknown", expected=401)
        self.call("ping", expected=204)
        self.call("ping", {}, expected=405)
        self.call("missing", expected=404)
        self.call("register", {"username": "Forbidden"}, expected=404)
        self.call("ping", admin=True, expected=404)
        self.action("acquire", raw=b"{", expected=400)
        self.action("acquire", {}, headers={"Content-Type": "text/plain"}, expected=415)
        self.action("acquire", raw=b"x" * 4097, expected=413)
        for action in ("heartbeat", "ready", "stop", "cancel-creation", "check-local-reuse", "tunnel-ticket",
                       "download", "upload", "commit", "commit-status", "close-download"):
            self.action(action, {}, expected=400)
        for action in ("backups", "restore-preview", "restore", "abandon-preview", "abandon"):
            self.action(action, {}, admin=True, expected=400)
        self.mark(self.mode + ": authentication, protocol errors and management isolation")

    def management(self):
        # 验证五类管理接口：查询与统计、用户禁用持久化、改名、确认删除以及错误请求。
        status = self.call("status", admin=True)
        require(status["version"] != "unknown", "Build version resource is missing")
        if status["nativeImage"]:
            require(0 < status["heap"]["maxBytes"] <= 512 * 1024 * 1024, "Native runtime heap cap is not 512 MiB")
            require(0 <= status["heap"]["usedBytes"] <= status["heap"]["maxBytes"], "Invalid Native heap usage")
            require(status["heap"]["committedBytes"] is None, "Native heap limit must not be reported as committed memory")
        accounts = {item["username"]: item for item in self.call("users", admin=True)["users"]}
        require(not accounts["Disabled"]["enabled"], "Disabled account was not retained across restart")
        self.call("worlds", user="Disabled", expected=401)
        self.call("users/enable", {"username": "missing"}, admin=True, expected=404)
        for path in ("status", "users"):
            self.call(path, expected=404)
        for action in ("detail", "history", "rename", "delete-preview", "delete"):
            self.action(action, {}, admin=True, expected=400)
        world = self.create(self.mode + " management")
        require(any(item["worldId"] == world for item in self.call("worlds", admin=True)["worlds"]), "Management list omitted world")
        self.action("detail", {"worldId": world}, admin=True)
        preview = self.action("delete-preview", {"worldId": world}, admin=True)
        renamed = self.action("rename", {"worldId": world, "expectedName": self.mode + " management", "name": self.mode + " renamed"}, admin=True)
        require(renamed["world"]["worldId"] == world, "Rename changed world identity")
        self.action("delete", dict(preview, confirm=True), admin=True, expected=409)
        preview = self.action("delete-preview", {"worldId": world}, admin=True)
        self.action("delete", preview, admin=True, expected=400)
        confirmed = dict(preview, confirm=True)
        deleted = self.action("delete", confirmed, admin=True)
        require(self.action("delete", confirmed, admin=True) == deleted, "Deletion retry differs")
        self.action("detail", {"worldId": world}, admin=True, expected=404)
        self.mark(self.mode + ": management queries, user status, rename and confirmed deletion")

    def scenario(self, *, verify):
        if verify:
            self.protocol_errors()
        name = self.mode + " PGO 世界"
        world = self.create(name)
        self.call("worlds", {"name": name}, admin=True, expected=409)
        self.call("worlds", {"name": ""}, admin=True, expected=400)
        self.action("backups", {"worldId": self.uid()}, admin=True, expected=404)
        self.action("acquire", {"worldId": self.uid(), "deviceId": self.uid(), "requestId": self.uid()}, expected=404)
        # 两个已注册用户并发获取同一新世界，必须恰好一人取得任期。
        race_world = self.create(self.mode + " concurrent acquire")
        contenders = [(user, {"worldId": race_world, "deviceId": self.uid(), "requestId": self.uid()})
                      for user in ("Host", "Guest")]
        def compete(contender):
            user, request = contender
            return self.action("acquire", request, user=user, expected=(201, 409))
        with ThreadPoolExecutor(max_workers=2) as jobs:
            outcomes = list(jobs.map(compete, contenders))
        require(sum("sessionId" in result for result in outcomes) == 1, "Concurrent acquire did not have exactly one winner")
        require(sum(result.get("code") == "WORLD_OWNED" for result in outcomes) == 1, "Concurrent acquire loser was not fenced")
        self.abandon(race_world)
        owner, view, acquisition = self.acquire(world)
        require(not view["hasSave"] and view["baseVersion"] is None, "New world unexpectedly has a snapshot")
        require(self.action("acquire", acquisition)["sessionId"] == owner["sessionId"], "Acquire retry changed ownership")
        self.action("heartbeat", owner, user="Guest", expected=403)
        self.action("ready", dict(owner, stage="SAVE_SYNCED", baseVersion=123), expected=409)
        download = transfer_request(dict(owner, baseVersion=None, uploadId=self.uid()))
        self.action("download", download, expected=409, poll=True, code="NO_SNAPSHOT")
        self.action("tunnel-ticket", {"worldId": world, "role": "join", "allowNewPlayer": False}, user="Guest", expected=409)
        with self.tunnel_flow(owner, "Host", None, steady=True, verify=verify):
            endpoint = self.worlds()[world]["endpoint"]
            self.commit(owner, "Host", None, 1, checkpoint=True)
            heartbeat = self.action("heartbeat", owner)
            require(heartbeat["phase"] == "RUNNING" and heartbeat["baseVersion"] == 1 and heartbeat["epoch"] == owner["epoch"],
                    "Checkpoint did not advance the base under the same running ownership")
            require(self.worlds()[world]["endpoint"] == endpoint, "Checkpoint changed the published endpoint")
        self.mark(self.mode + ": live checkpoint under the active hosting term")
        backup_hash = self.commit(owner, "Host", 1, 2, corrupt=verify)["manifestHash"]
        self.action("acquire", acquisition, expected=409)
        self.mark(self.mode + ": empty world, idempotent acquire and stopped upload")

        owner2, view, _ = self.acquire(world, "Guest")
        require(view["hasSave"] and view["baseVersion"] == 2 and view["manifestHash"] == backup_hash,
                "Next owner did not receive authoritative version and digest")
        self.download(owner2, "Guest", 2, backup_hash)
        self.mark(self.mode + ": mapped-v1 checkpoint, 255/256-byte names, long directory and >3072-byte path")
        upload = transfer_request(dict(owner2, baseVersion=2, uploadId=self.uid()))
        self.action("upload", upload, user="Guest", expected=409)
        with self.tunnel_flow(owner2, "Guest", 2, steady=True):
            pass
        self.commit(owner2, "Guest", 2, 3)
        preview = self.action("restore-preview", {"worldId": world, "backupVersion": 2}, admin=True)
        self.action("restore", preview, admin=True, expected=400, code="RESTORE_CONFIRMATION_REQUIRED")
        restore = dict(preview, confirm=True)
        restored = self.action("restore", restore, admin=True, poll=True)
        require(restored["version"] == 4, "Restore did not publish a new version")
        require(self.action("restore", restore, admin=True, poll=True) == restored, "Restore retry differs")
        self.action("restore-preview", {"worldId": world, "backupVersion": 999}, admin=True, expected=404)
        self.mark(self.mode + ": download, second host commit, backup restore and retries")

        old, _, _ = self.acquire(world)
        self.abandon(world)
        self.action("heartbeat", old, expected=409)
        reuse = {"worldId": world, "deviceId": old["deviceId"], "sourceEpoch": old["epoch"], "baseVersion": 4}
        require(self.action("check-local-reuse", reuse)["allowed"], "Immediate local reuse should be eligible")
        reused, _, _ = self.acquire(world, extra={key: value for key, value in reuse.items() if key != "worldId"})
        self.action("cancel-creation", reused, expected=409)
        self.abandon(world)
        intervening, _, _ = self.acquire(world, "Guest")
        self.abandon(world)
        require(intervening["epoch"] > reused["epoch"], "Epoch did not advance")
        reuse["sourceEpoch"] = reused["epoch"]
        require(not self.action("check-local-reuse", reuse)["allowed"], "Intervening host allowed stale local reuse")
        self.action("acquire", dict(reuse, requestId=self.uid()), expected=409, code="LOCAL_REUSE_NOT_ALLOWED")
        final_owner, _, _ = self.acquire(world)
        self.download(final_owner, "Host", 4, backup_hash)
        receipt = self.commit(final_owner, "Host", 4, 5)
        backups = self.action("backups", {"worldId": world}, admin=True)
        require(backups["currentVersion"] == 5, "Backup list lost current authority")
        history = self.action("history", {"worldId": world}, admin=True)
        require({"COMMIT", "RESTORE", "ABANDON"}.issubset({item["type"] for item in history["events"]}), "Management history omitted events")
        page = self.action("history", {"worldId": world, "limit": 1}, admin=True)
        require(page["hasMore"], "History page cursor is missing")
        older = self.action("history", {"worldId": world, "limit": 1, "beforeEpoch": page["nextBeforeEpoch"]}, admin=True)
        require(older["events"][0]["epoch"] < page["events"][0]["epoch"], "History pagination did not advance")
        self.action("abandon-preview", {"worldId": world}, admin=True, expected=409)
        self.mark(self.mode + ": revocation, stale epoch, local reuse fencing and retention")

        cancelled_world = self.create(self.mode + " cancelled")
        cancelled, _, _ = self.acquire(cancelled_world)
        self.action("cancel-creation", cancelled, expected=204)
        self.action("cancel-creation", cancelled, expected=204)
        require(self.worlds()[cancelled_world]["status"] == "FREE", "Cancelled creation retained ownership")
        require(self.action("history", {"worldId": cancelled_world}, admin=True)["events"][0]["type"] == "CANCEL_CREATION", "Cancellation history is missing")
        recovery_world = self.create(self.mode + " restart recovery")
        pending, _, _ = self.acquire(recovery_world)
        self.action("ready", dict(pending, stage="SAVE_SYNCED", baseVersion=None))
        # 为下一次启动准备过期和未过期的孤立候选，验证临时目录清理的时间边界。
        for name in (".candidate-expired-pgo", ".candidate-fresh-pgo"):
            fixture = self.root / "data/worlds" / world / name
            fixture.mkdir()
            (fixture / "orphan.bin").write_bytes(b"isolated training fixture")
            if "expired" in name:
                os.utime(fixture, (0, 0))
        return receipt, pending

    def recover(self, receipt, pending):
        # 验证重启后的回执和未提交任期仍存在，其他用户不能自动接管。
        published_version = receipt["baseVersion"] + 1
        require(self.action("commit-status", receipt)["version"] == published_version, "Receipt lost after restart")
        deadline = time.monotonic() + 15
        expired = self.root / "data/worlds" / receipt["worldId"] / ".candidate-expired-pgo"
        while True:
            backups = self.action("backups", {"worldId": receipt["worldId"]}, admin=True)
            if {entry["version"] for entry in backups["backups"]} == {published_version - 1, published_version} and not expired.exists():
                break
            require(time.monotonic() < deadline, "Retention did not remove old backups or expired temporary fixture")
            time.sleep(0.05)
        fresh = expired.with_name(".candidate-fresh-pgo")
        require(fresh.is_dir(), "Retention removed an unexpired temporary fixture")
        require(self.worlds()[pending["worldId"]]["status"] == "RECOVERY_REQUIRED", "Restart did not retain pending ownership")
        self.action("acquire", {"worldId": pending["worldId"], "deviceId": self.uid(), "requestId": self.uid()}, user="Guest", expected=409)
        self.action("ready", dict(pending, stage="RESUME", baseVersion=None))
        with self.tunnel_flow(pending, "Host", None) as certificate:
            pass
        self.commit(pending, "Host", None, 1)
        self.mark(self.mode + ": restart ownership recovery and persistent receipts")
        return certificate

    def prepare_interrupted_handover(self, ssh):
        world = self.create("Release acceptance handover")
        owner, _, _ = self.acquire(world)
        with self.host_tunnel(owner, "Host", None):
            pass
        # 轮询隧道关闭后的状态，不能把恢复路径当成正常停止。
        deadline = time.monotonic() + 15
        while self.worlds()[world]["status"] != "RECOVERY_REQUIRED":
            require(time.monotonic() < deadline, "Disconnected host remained joinable")
            time.sleep(0.05)
        self.action("tunnel-ticket", {"worldId": world, "role": "join", "allowNewPlayer": False}, user="Guest", expected=409)
        self.action("acquire", {"worldId": world, "deviceId": self.uid(), "requestId": self.uid()}, user="Guest", expected=409)
        with self.tunnel_flow(owner, "Host", None):
            require(self.action("heartbeat", owner)["epoch"] == owner["epoch"], "Tunnel reconnection changed ownership")
        self.mark(self.mode + ": host tunnel disconnect and re-publication in the same epoch")

        first = self.commit(owner, "Host", None, 1, ssh=ssh)
        next_owner, view, _ = self.acquire(world, "Guest")
        require(view["baseVersion"] == 1, "Handover did not load the first owner's save")
        with tempfile.TemporaryDirectory(dir=disk_path(self.root), prefix="client-") as temporary:
            self.download(next_owner, "Guest", 1, first["manifestHash"], ssh=ssh, destination=Path(temporary))
        with self.host_tunnel(next_owner, "Guest", 1):
            pass
        partial = self.prepare_commit(next_owner, "Guest", 1, 2, ssh=ssh, incomplete=True)
        require(self.action("heartbeat", next_owner, user="Guest")["phase"] == "COMMITTING", "Partial upload was not staged")
        return partial

    def finish_interrupted_handover(self, command, ssh):
        world = command["worldId"]
        require(self.worlds()[world]["status"] == "RECOVERY_REQUIRED", "Unfinished upload became available after abrupt shutdown")
        self.action("acquire", {"worldId": world, "deviceId": self.uid(), "requestId": self.uid()}, expected=409)
        owner = {key: command[key] for key in ("worldId", "deviceId", "sessionId", "epoch")}
        self.action("ready", dict(owner, stage="RESUME", baseVersion=1), user="Guest", expected=409)
        require(self.action("commit-status", command, user="Guest")["version"] is None, "Partial upload had a commit receipt")
        self.action("commit", command, user="Guest", expected=503, poll=True, code="SNAPSHOT_TRANSFER_FAILED")
        backups = self.action("backups", {"worldId": world}, admin=True)
        require(backups["currentVersion"] == 1, "Incomplete snapshot replaced the authoritative save")
        with tempfile.TemporaryDirectory(dir=disk_path(self.root), prefix="client-") as temporary:
            payload = Path(temporary)
            digest = write_snapshot(payload, world, 2)
            require(digest == command["manifestHash"], "Upload retry changed the original manifest")
            self.stage_upload(command, "Guest", payload, ssh=ssh)
        self.publish(command, "Guest")
        returned, view, _ = self.acquire(world)
        require(view["baseVersion"] == 2 and returned["epoch"] > command["epoch"], "Next tenure did not start from the recovered save")
        with tempfile.TemporaryDirectory(dir=disk_path(self.root), prefix="client-") as temporary:
            destination = Path(temporary)
            if ssh is not None:
                # 用旧客户端副本铺底，经 rsync 验证增量覆盖和删除均生效。
                write_snapshot(destination, world, 1)
            self.download(returned, "Host", 2, command["manifestHash"], ssh=ssh, destination=destination)
        self.abandon(world)
        transport = " via SSH/rsync" if ssh is not None else ""
        self.mark(self.mode + ": staged upload recovered after process kill; A-B-A handover" + transport)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work-dir", required=True, type=Path)
    run_mode = parser.add_mutually_exclusive_group()
    run_mode.add_argument("--collect-profiles", action="store_true")
    run_mode.add_argument("--check-training", action="store_true",
                          help="Run the PGO scenarios on the server JAR without collecting native profiles")
    run_mode.add_argument("--real-rsync", action="store_true", help="Run the release handover through a local OpenSSH/rrsync fixture")
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("Expected executable after --")
    check_sample_paths()
    command[0] = str(Path(command[0]).resolve())
    root = args.work_dir.resolve()
    root.mkdir(parents=True, mode=0o700, exist_ok=False)
    if args.collect_profiles:
        (root / "profiles").mkdir()
    (root / "data").mkdir()
    properties = {"retention.recent-versions": 2, "retention.daily-backup-days": 0, "retention.minimum-free-bytes": 0}
    with ExitStack() as fixtures:
        ssh = None
        if args.real_rsync:
            from acceptance_ssh import running_ssh
            ssh = fixtures.enter_context(running_ssh(root))
            properties.update(ssh.properties)
        else:
            # 采样只需签发传输票据的合成主机公钥。
            key = b"ssh-ed25519"
            public = struct.pack(">I", len(key)) + key + struct.pack(">I", 32) + hashlib.sha256(b"training-host").digest()
            (root / "data/host.pub").write_text("ssh-ed25519 " + base64.b64encode(public).decode() + "\n", encoding="ascii")
            properties["ssh.host-public-key-file"] = "data/host.pub"
        run_workload(command, root, properties, args.collect_profiles, ssh,
                     training=args.collect_profiles or args.check_training)


def run_workload(command, root, properties, collect_profiles, ssh, *, training):
    workload = Workload(root)
    receipt = pending = certificate = interrupted = None
    for attempt, mode in enumerate(("wss", "tcp", "tcp"), 1):
        profile = root / "profiles" / f"{attempt}-{mode}.iprof" if collect_profiles else None
        crash = attempt == 2 and not training
        with smoke.running_server(command, root, mode, attempt, properties=properties, profile=profile, crash=crash) as ports:
            workload.api, workload.admin, workload.port = ports
            workload.mode = mode
            if attempt == 1:
                workload.register("Host")
                workload.register("Guest")
                workload.register("VisitorOne")
                workload.register("VisitorTwo")
                old_auth = workload.users["Guest"]
                workload.call("register", {"username": "Guest"}, admin=True, expected=409)
                workload.register("Guest", overwrite=True)
                workload.call("worlds", headers={"Authorization": old_auth}, expected=401)
                workload.register("Disabled")
                workload.call("users/disable", {"username": "Disabled"}, admin=True)
            workload.management()
            if pending is not None:
                reloaded = workload.recover(receipt, pending)
                if certificate is not None:
                    require(certificate == reloaded, "TCP TLS certificate changed after restart")
                certificate = reloaded
            if attempt < 3:
                receipt, pending = workload.scenario(verify=not training)
            else:
                if interrupted is not None:
                    workload.finish_interrupted_handover(interrupted, ssh)
                for _ in range(128):
                    workload.call("worlds")
            if crash:
                interrupted = workload.prepare_interrupted_handover(ssh)
    summary = {"scenarios": workload.scenarios, "requests": workload.requests,
               "forwardedBytes": workload.forwarded, "profilesCollected": collect_profiles,
               "realRsync": ssh is not None}
    (root / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"Fixed workload passed: {len(workload.scenarios)} scenarios, {sum(workload.requests.values())} requests, "
          f"{workload.forwarded} forwarded bytes", flush=True)


if __name__ == "__main__":
    main()
