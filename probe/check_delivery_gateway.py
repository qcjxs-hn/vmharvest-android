"""Run the Android claim journal and HTTP client against a disposable Capture-Dispatcher."""
import argparse
import hashlib
import json
import logging
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading


def compile_probe(root, out):
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"

    def jar(group, artifact, version):
        return str(next((cache / group / artifact / version).rglob(f"{artifact}-{version}.jar")))

    kotlin = "org.jetbrains.kotlin"
    stdlib = jar(kotlin, "kotlin-stdlib", "2.1.10")
    jars = [jar(kotlin, "kotlin-compiler-embeddable", "2.1.10"), stdlib,
            jar(kotlin, "kotlin-script-runtime", "2.1.10"), jar(kotlin, "kotlin-reflect", "1.6.10"),
            jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
            jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"),
            jar("org.jetbrains", "annotations", "13.0")]
    android = Path(os.environ["ANDROID_HOME"]) / "platforms/android-35/android.jar"
    sources = root / "app/src/main/java/com/vmharvest/agent"
    subprocess.run(["javac", "-encoding", "UTF-8", "-d", str(out),
                    *map(str, (root / "probe/javastub").rglob("*.java"))], check=True)
    cp = os.pathsep.join([str(out), stdlib, str(android)])
    subprocess.run(["java", "-Xmx384m", "-cp", os.pathsep.join(jars),
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-reflect", "-no-stdlib",
                    "-jvm-target", "17", "-classpath", cp, "-d", str(out),
                    str(sources / "DispatcherClient.kt"), str(sources / "LoginCodeChannel.kt"), str(sources / "ClaimDelivery.kt"), str(sources / "ImageCollage.kt"), str(sources / "ClaimFinalizer.kt"),
                    str(sources / "CaptureProgram.kt"), str(sources / "CaptureDecisions.kt"),
                    str(sources / "ResultOcr.kt"), *map(str, (root / "probe/conditional").glob("*.kt")),
                    str(root / "probe/ClaimDeliveryProbe.kt")], check=True)
    return ["java", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-cp", cp, "com.vmharvest.agent.ClaimDeliveryProbeKt"]


def verify(dispatcher, tmp, java, only_game=None):
    sys.path[:0] = [str(dispatcher), str(dispatcher / "tests")]
    from cryptography.fernet import Fernet
    from flask import request
    from werkzeug.serving import make_server
    from capture_dispatcher.app import create_app
    from capture_dispatcher.config import AppConfig
    from capture_dispatcher.dispatcher import DispatcherService
    from capture_dispatcher.store import MemoryStore
    from test_mobile_dispatcher import Callback, FakeBackend
    from test_mobile_gateway import png
    from fixture_objects import Objects

    cases = [(9004, "cancel", "role_info", "cancelled", 1), (9004, "interrupted", "role_info", "failed", 2),
             (9004, "empty", "role_info", "failed", 0), (9004, "upload", "role_info", "done", 2),
             (9004, "retry", "role_info", "done", 1), (9004, "published", "inventory", "done", 4),
             (9004, "commit", "role_info", "done", 1), (9001, "success", "role_info", "failed", 1),
             (9005, "success", "bag", "failed", 1), (9004, "fields", "role_info", "failed", 1)]
    cases.append((9004, "sms", "role_info", "failed", 1))
    cases.extend([(9004, "series", "inventory", "done", 3), (9004, "collage", "inventory", "done", 3)])
    config_path = tmp / "mobile.json"
    config_path.write_text(json.dumps({
        "data_dir": "mobile-data", "encryption_key": Fernet.generate_key().decode(),
        "auto_dispatch": False, "devices": [{"device_id": f"qa-{game}", "game_id": game,
        "token_sha256": hashlib.sha256(f"offline-device-token-{game}".encode()).hexdigest()} for game in [9001, 9004, 9005]] +
            [{"device_id": "qa-other", "game_id": 9004, "token_sha256": hashlib.sha256(b"offline-device-token-other").hexdigest()}]}))
    config = AppConfig(project_root=str(tmp), start_background_threads=False,
                       mobile_config_file=str(config_path), expose_api_need_verify=False)
    db, callbacks = MemoryStore(), Callback()
    db.upsert_api_credential({"app_key": "local", "app_secret": "local-test-secret",
        "callback_url": "https://fixture.invalid/callback", "callback_status": "enabled"})
    service = DispatcherService(config, db, backend=FakeBackend(), callback_client=callbacks)
    objects = Objects(tmp)
    service.oss = service.mobile.store.oss = objects
    java = [java[0], "-Djavax.net.ssl.trustStore=" + str(objects.trust), "-Djavax.net.ssl.trustStorePassword=fixture123", *java[1:]]
    app = create_app(config, service)
    app.config["TESTING"] = True
    logging.getLogger("werkzeug").setLevel(logging.ERROR)
    faults = {}

    @app.before_request
    def fixture_fault():
        if faults.get("manifest") and request.path.endswith("/manifest"):
            faults.pop("manifest")
            return {"code": 503, "message": "fixture retry"}, 503

    @app.after_request
    def drop_commit_reply(response):
        if request.path.endswith("/login-challenge") and response.status_code == 200:
            service.mobile.store.submit_login_code(request.view_args["identity"], request.view_args["task_id"], "123456")
        if ((faults.get("commit") and request.path.endswith("/complete")) or
                (faults.get("cleanup") and request.path.endswith("/cleanup"))) and response.status_code == 200:
            faults.clear()
            response.status_code = 503
        return response

    server = make_server("127.0.0.1", 0, app, threaded=True)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    base = f"http://127.0.0.1:{server.server_port}/internal/mobile"
    sample = png()
    (tmp / "fixture.png").write_bytes(sample)
    from PIL import Image, ImageDraw
    series = []
    for page in (2, 3, 10):
        image = Image.new("RGB", (40, 20))
        paint = ImageDraw.Draw(image)
        if page != 3:
            paint.rectangle((0,0,9,9), fill="red")
            paint.rectangle((10,0,19,9), fill="lime")
        paint.rectangle((0,10,19,19), fill=(0,0,page))
        paint.rectangle((10,10,19,19), fill=(0,0,page+20))
        paint.rectangle((20,0,29,9), fill="red")  # Lacks the icon.
        file = tmp / f"bag_{page}.png"
        image.save(file)
        series.append(file.read_bytes())
    try:
        for game, mode, category, expected, image_count in cases:
            if only_game is not None and only_game != game:
                continue
            device = "qa-other" if mode == "published" else f"qa-{game}"
            token = "offline-device-token-" + device.removeprefix("qa-")
            client = app.test_client()
            reply = client.post(f"/internal/mobile/devices/{device}/heartbeat",
                        json={"session_id": "a" * 32, "stage": "idle", "ready": True},
                        headers={"Authorization": "Bearer " + token})
            assert reply.status_code == 200, reply.json
            payload = {"game_id": game, "worker_id": f"mobile-{device}",
                       "login_mode": "password" if game == 9001 else "phone_code",
                       "base_info": {"account": "19900000000", "server": "测试区"},
                       "capture_options": {category: True}}
            if game == 9001:
                payload["base_info"].update(account="13800138000", password="secret")
            if mode == "published":
                payload["capture_options"] = dict.fromkeys(["inventory", "appearance", "pets", "welfare"], True)
            job = service.submit_capture(payload, app_key="local")["job_id"]
            service.dispatch_once()
            state = db.get_job(job)
            assert state.get("backend_task_id") == job, (game, mode, state["status"], state.get("blocked_reason"), state.get("error"))
            faults.clear()
            if mode == "retry":
                faults["manifest"] = True
            if mode == "commit":
                faults["commit"] = True
            objects.deny_second = mode == "upload"
            with subprocess.Popen([*java, base, device, str(tmp), mode, category], text=True,
                                  encoding="utf-8", stdin=subprocess.PIPE, stdout=subprocess.PIPE) as worker:
                assert worker.stdout.readline().strip() == "RECORDED"
                if mode == "cancel":
                    service.cancel_job(job)
                worker.stdin.write("continue\n")
                worker.stdin.flush()
                if mode in {"upload", "retry", "commit"}:
                    assert worker.stdout.readline().strip() == "RETRY"
                    if mode == "upload":
                        assert objects.denied == 2
                        assert len([key for key in objects.saved if job in key]) == 1
                        assert db.get_job(job)["status"] not in {"done", "failed", "cancelled"}
                        objects.deny_second = False
                    worker.stdin.write("retry\n")
                    worker.stdin.flush()
                result, _ = worker.communicate(timeout=30)
                assert worker.returncode == 0, result
            receipt = json.loads(result.splitlines()[-1])
            assert (receipt["status"], len(receipt["images"])) == (expected, image_count), receipt
            if mode in {"fields", "retry"}:
                assert receipt["properties"] == [{"fieldKey": "level", "fieldName": "等级", "fieldValue": "0"}], receipt
            if mode in {"series", "collage"}:
                assert {p["fieldKey"]: p["fieldValue"] for p in receipt["properties"]} == {
                    "count":"2", "items":"2\n10", "card":"2 · 22\n10 · 30",
                    "preferred":"10", "missingSource":"22", "unreadableSource":"22"}
            if mode == "fields":
                assert [entry["path"] for entry in receipt["diagnostics"]] == ["task_failure.png"], receipt
                assert all("task_failure" not in row["path"] for row in receipt["images"])
            if mode == "retry":
                assert receipt["cleanup_status"] == "pending" and not receipt["credentials_cleared"]
            if mode == "published":
                assert set(i["path"] for i in receipt["images"]) == {"02_inventory.png", "05_pets.png", "07_appearance.png", "12_welfare.png"}
            service.poll_once()
            service.callback_once()
            terminal = [e for e in callbacks.events if e["data"].get("taskId") == job
                        and e["data"].get("taskStatus") == expected]
            assert len(terminal) == 1, (mode, callbacks.events)
            assert len(terminal[0]["data"]["content"]["images"]) == image_count, terminal
            for url in terminal[0]["data"]["content"]["images"]:
                data = objects.fetch(url)
                if mode == "collage" and data != sample:
                    import io
                    with Image.open(io.BytesIO(data)) as image:
                        assert image.size == (160, 80)
                        assert image.getpixel((140, 62))[3] == 0
                        assert image.getpixel((12, 30))[2] == 2 and image.getpixel((12, 70))[2] == 10
                else:
                    assert data in (series if mode == "series" else [sample])
            if mode == "collage":
                paths = [row["path"] for row in receipt["images"]]
                assert sum("collage" in path for path in paths) == 1
                assert sum("misc" in path for path in paths) == 2
            if receipt.get("cleanup_status") == "pending":
                assert not service.mobile.store.available(device)
                if mode == "commit":
                    faults["cleanup"] = True
                action = "confirm-retry" if mode == "commit" else "confirm"
                subprocess.run([*java, base, device, str(tmp), action, job], check=True)
                reply = client.post(f"/internal/mobile/devices/{device}/heartbeat",
                            json={"session_id": "a" * 32, "stage": "idle", "ready": True},
                            headers={"Authorization": "Bearer " + token})
                assert reply.status_code == 200 and service.mobile.store.available(device)
            print(f"PASS {game} {mode} {expected} callback images={image_count}", flush=True)
    finally:
        server.shutdown()
        thread.join()
        server.server_close()
        objects.close()
        logging.shutdown()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    root = Path(__file__).resolve().parents[1]
    parser.add_argument("--dispatcher", type=Path, default=root.parent / "Capture-Dispatcher")
    parser.add_argument("--game", type=int, choices=[9001, 9004, 9005])
    options = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="android-delivery-") as temp:
        tmp = Path(temp)
        classes = tmp / "classes"
        classes.mkdir()
        verify(options.dispatcher.resolve(), tmp, compile_probe(root, classes), options.game)
