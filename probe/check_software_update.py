"""Compile only the update integration against the existing debug classes and run a local signed fixture."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile


ROOT = Path(__file__).resolve().parents[1]
CACHE = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"


def dep(group, name, version):
    return next((CACHE / group / name / version).rglob(f"{name}-{version}.jar"))


def run(args, **kwargs):
    return subprocess.run([str(a) for a in args], cwd=ROOT, check=True, **kwargs)


def main():
    host = ROOT / "app/build/tmp/kotlin-classes/debug"
    if not (host / "com/vmharvest/agent/AgentService.class").is_file():
        raise RuntimeError("The app's existing debug class files are required for this isolated integration compile")
    std = dep("org.jetbrains.kotlin", "kotlin-stdlib", "2.1.10")
    compiler = [std, dep("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.1.10"),
                dep("org.jetbrains.kotlin", "kotlin-script-runtime", "2.1.10"),
                dep("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
                dep("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
                dep("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"),
                dep("org.jetbrains", "annotations", "13.0")]
    bc = dep("org.bouncycastle", "bcprov-jdk18on", "1.79")
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ["ANDROID_SDK_ROOT"]) / "platforms/android-35/android.jar"
    with tempfile.TemporaryDirectory(prefix="vmharvest-update-check-") as work:
        temp = Path(work)
        init = temp / "inspect.gradle"
        init.write_text("""gradle.afterProject { p ->
            if (p.path == ':app') p.tasks.register('softwareProbeClasspath') {
                doLast { new File(System.getenv('VMH_PROBE_CP')).text = p.tasks.named('compileDebugKotlin').get().libraries.asPath }
            }
        }""", encoding="utf-8")
        saved = temp / "classpath"
        wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
        options = ["--offline"] if "--offline" in sys.argv else []
        run([wrapper, *options, "--max-workers=1", "-q", "-I", init, ":app:softwareProbeClasspath"],
            env={**os.environ, "VMH_PROBE_CP": str(saved)})
        kotlin = ROOT / "app/src/main/java/com/vmharvest/agent"
        out = temp / "classes"
        out.mkdir()
        java = ROOT / "app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
        cp = os.pathsep.join(map(str, [sdk, host, java, std, bc, saved.read_text(encoding="utf-8")]))
        args = ["-no-stdlib", "-no-reflect", "-jvm-target", "17", "-Xfriend-paths=" + str(host), "-cp", cp,
                "-d", out, *(kotlin / (n + ".kt") for n in ("SoftwareRelease", "SoftwareUpdate", "MainActivity", "AppConfig", "AgentService",
                    "CaptureProgram", "CaptureDecisions", "CaptureProgramStore", "ClaimDelivery", "RootShell",
                    "engine/StepRunner", "engine/CaptureEngine", "engine/ShotWriter")),
                ROOT / "probe/SoftwareUpdateCheck.kt", ROOT / "probe/CaptureEngineUpdateCheck.kt"]
        options = temp / "options"
        options.write_text("\n".join('"' + str(v).replace("\\", "/") + '"' for v in args), encoding="utf-8")
        run(["java", "-XX:ActiveProcessorCount=2", "-cp", os.pathsep.join(map(str, compiler)),
             "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "@" + str(options)])
        run(["javac", "-encoding", "UTF-8", "-d", out, *sorted((ROOT / "probe/javastub/org/json").glob("*.java")),
             *sorted((ROOT / "probe/enginefixture").rglob("*.java"))])
        for check in ("SoftwareUpdateCheckKt", "CaptureEngineUpdateCheckKt"):
            fixtures = [sys.argv[sys.argv.index(flag) + 1] for flag in ("--program", "--release-directory")
                        if check.startswith("CaptureEngine") and flag in sys.argv]
            run(["java", "-XX:ActiveProcessorCount=2", "-Djava.awt.headless=true", "-cp", os.pathsep.join(map(str, [out, std, bc, sdk, host])),
                 "com.vmharvest.agent." + check, *fixtures])


if __name__ == "__main__":
    main()
