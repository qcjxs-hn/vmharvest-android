"""Local Android CPython worker: no device credentials, network permission, or root grant."""
import ast
import base64
import contextlib
import inspect
import io
import json
import os
import tempfile
from pathlib import Path


def confine_process():
    """OS filters stay effective even when a script calls native code or Java directly."""
    import ctypes
    import platform
    architecture = platform.machine().lower()
    if architecture in {"aarch64", "arm64"}:
        arch, socket_nr, exec_nr, execat_nr, seccomp_nr = 0xC00000B7, 198, 221, 281, 277
    elif architecture in {"x86_64", "amd64"}:
        arch, socket_nr, exec_nr, execat_nr, seccomp_nr = 0xC000003E, 41, 59, 322, 317
    else:
        raise RuntimeError("Unsupported sandbox architecture")

    class Filter(ctypes.Structure):
        _fields_ = [("code", ctypes.c_ushort), ("jt", ctypes.c_ubyte),
                    ("jf", ctypes.c_ubyte), ("k", ctypes.c_uint)]

    class Program(ctypes.Structure):
        _fields_ = [("length", ctypes.c_ushort), ("filter", ctypes.POINTER(Filter))]

    # The filter is installed on every runtime thread. Deny exec and INET socket creation.
    instructions = [
        (0x20, 0, 0, 4), (0x15, 1, 0, arch), (0x06, 0, 0, 0x80000000),
        (0x20, 0, 0, 0),
        (0x15, 0, 1, exec_nr), (0x06, 0, 0, 0x00050001),
        (0x15, 0, 1, execat_nr), (0x06, 0, 0, 0x00050001),
        (0x15, 0, 4, socket_nr), (0x20, 0, 0, 16),
        (0x15, 1, 0, 2), (0x15, 0, 1, 10),
        (0x06, 0, 0, 0x00050001), (0x06, 0, 0, 0x7FFF0000),
    ]
    filters = (Filter * len(instructions))(*(Filter(*row) for row in instructions))
    program = Program(len(instructions), filters)
    libc = ctypes.CDLL(None, use_errno=True)
    if libc.prctl(38, 1, 0, 0, 0) != 0 or libc.syscall(seccomp_nr, 1, 1, ctypes.byref(program)) != 0:
        raise RuntimeError("Cannot enforce the runtime sandbox")


class Pipe:
    def __init__(self, incoming, outgoing):
        self.incoming, self.outgoing = incoming, outgoing

    def read(self):
        from java import jarray, jbyte
        if not hasattr(self, "pending"):
            self.pending = bytearray()
            self.buffer = jarray(jbyte)(8192)
        while b"\n" not in self.pending:
            count = self.incoming.read(self.buffer, 0, len(self.buffer))
            if count < 0:
                raise EOFError("Agent disconnected")
            self.pending.extend(bytes(self.buffer)[:count])
            if len(self.pending) > 24 * 1024 * 1024:
                raise ValueError("Message too large")
        line, _, self.pending = self.pending.partition(b"\n")
        return json.loads(line.decode("utf-8"))

    def send(self, message):
        data = (json.dumps(message, ensure_ascii=True, allow_nan=False) + "\n").encode()
        if len(data) > 24 * 1024 * 1024:
            raise ValueError("Message too large")
        self.outgoing.write(data)
        self.outgoing.flush()

    def call(self, op, **args):
        self.send({"op": op, "args": args})
        reply = self.read()
        if not reply.get("ok"):
            raise RuntimeError(reply.get("error", "Agent operation failed"))
        return reply.get("value")


class Context:
    def __init__(self, pipe, job, directory):
        self._pipe = pipe
        self.flow = job["flow"]
        self.width, self.height = job["width"], job["height"]
        self.capture_options = job.get("capture_options", {})
        self.sections = [key for key, value in self.capture_options.items() if value and key != "all"] or None
        self.output_dir = Path(directory)
        self._published = set()

    def log(self, message): return self._pipe.call("log", message=str(message)[:2048])
    def wait(self, seconds): return self._pipe.call("wait", seconds=seconds)
    def screenshot(self): return base64.b64decode(self._pipe.call("screenshot"), validate=True)
    def ocr(self, png=None):
        return self._pipe.call("ocr", **({"png": base64.b64encode(png).decode()} if png is not None else {}))
    def visible(self, text): return self._find(text) is not None
    def _find(self, text):
        blocks = self.ocr()
        return next((b for b in blocks if b["text"] == text), None) or next((b for b in blocks if text in b["text"]), None)
    def check(self, text, *, timeout=0, retries=0, on_missing="stop"):
        import time
        for _ in range(max(0, min(int(retries), 10)) + 1):
            deadline = time.monotonic() + max(0, min(float(timeout), 120))
            while True:
                if self.visible(text): return True
                if time.monotonic() >= deadline: break
                self.wait(0.2)
        if on_missing == "skip": return False
        raise RuntimeError("Target text not found")
    def tap(self, x, y=None):
        if y is None:
            hit = self._find(x)
            if hit is None: raise RuntimeError("Target text not found")
            x, y = hit["cx"], hit["cy"]
        return self._pipe.call("tap", x=x, y=y)
    def press(self, key): return self._pipe.call("press", key=key)
    def input_text(self, text): return self._pipe.call("input_text", text=text)
    def swipe(self, x1, y1, x2, y2, duration_ms=300):
        return self._pipe.call("swipe", x1=x1, y1=y1, x2=x2, y2=y2, duration_ms=duration_ms)
    def shot(self, filename, png=None, *, text=None):
        if text is not None: self.check(text)
        self._pipe.call("shot", filename=filename, **({"png": base64.b64encode(png).decode()} if png is not None else {}))
        self._published.add(filename)
        return filename
    def detect(self, label=None, png=None):
        return self._pipe.call("detect", label=label, **({"png": base64.b64encode(png).decode()} if png is not None else {}))
    def detect_one(self, label=None, png=None):
        return max(self.detect(label, png), key=lambda b: b.get("score", 0), default=None)
    def local_ai(self, prompt="Describe the current screen"):
        return self._pipe.call("local_ai", prompt=prompt)


class Logs(io.TextIOBase):
    def __init__(self, ctx): self.ctx = ctx
    def write(self, value):
        for line in value.splitlines():
            if line.strip(): self.ctx.log(line)
        return len(value)


def run(incoming, outgoing, cache):
    pipe = Pipe(incoming, outgoing)
    try:
        job = pipe.read()
        source = job["source"]
        if not isinstance(source, str) or len(source.encode("utf-8")) > 65536:
            raise ValueError("Python source exceeds 64 KiB")
        tree = ast.parse(source, "collector.py")
        code = compile(tree, "collector.py", "exec", dont_inherit=True)
        # Resolve the JNI pipe adapter before applying the irreversible syscall filter.
        from java import jarray, jbyte
        confine_process()
        with tempfile.TemporaryDirectory(prefix="capture-", dir=cache) as directory:
            os.chdir(directory)
            ctx = Context(pipe, job, directory)
            namespace = {"__name__": "__main__", "__file__": "collector.py", "ctx": ctx}
            with contextlib.redirect_stdout(Logs(ctx)), contextlib.redirect_stderr(Logs(ctx)):
                exec(code, namespace)
                direct = any(isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id in {"run", "main"}
                             for node in tree.body if isinstance(node, ast.Expr) for n in ast.walk(node))
                guarded = any(isinstance(n, ast.If) and any(isinstance(v, ast.Name) and v.id == "__name__"
                              for v in ast.walk(n.test)) for n in tree.body)
                if not direct and not guarded:
                    function = namespace.get("run") or namespace.get("main")
                    if not callable(function): raise ValueError("Define run(ctx) or main()")
                    result = function(ctx) if namespace.get("run") is function else function()
                    if inspect.isawaitable(result):
                        import asyncio
                        result = asyncio.run(result)
                    if type(result) is int and result != 0: raise RuntimeError("Nonzero collector exit")
                total = 0
                for index, file in enumerate(sorted(Path(directory).glob("*.png"))):
                    if file.name in ctx._published:
                        continue
                    if index >= 200 or file.is_symlink() or file.stat().st_size > 16 * 1024 * 1024:
                        raise ValueError("Output image limit exceeded")
                    total += file.stat().st_size
                    if total > 128 * 1024 * 1024:
                        raise ValueError("Output image limit exceeded")
                    ctx.shot(file.name, file.read_bytes())
        pipe.send({"op": "done", "ok": True})
    except SystemExit as error:
        pipe.send({"op": "done", "ok": error.code in (None, 0)})
    except BaseException as error:
        # Detailed exceptions may contain task secrets; report only the type to the Agent.
        reply = {"op": "done", "ok": False, "error": type(error).__name__}
        if locals().get("job", {}).get("debug"):
            import traceback
            reply["trace"] = traceback.format_exc()
        pipe.send(reply)
