"""Compile the device-free parity checks against the current debug app classes."""
import os
from pathlib import Path
import subprocess
import tempfile


def main():
    root = Path(__file__).resolve().parents[1]
    classes = root / "app/build/tmp/kotlin-classes/debug"
    cache = Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"

    def jar(group, name, version):
        return str(next((cache / group / name / version).rglob(f"{name}-{version}.jar")))

    k = "org.jetbrains.kotlin"
    std = jar(k, "kotlin-stdlib", "2.1.10")
    compiler = [jar(k, "kotlin-compiler-embeddable", "2.1.10"), std,
                jar(k, "kotlin-script-runtime", "2.1.10"), jar(k, "kotlin-reflect", "1.6.10"),
                jar("org.jetbrains.intellij.deps", "trove4j", "1.0.20200330"),
                jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.6.4"),
                jar("org.jetbrains", "annotations", "13.0")]
    sdk = Path(os.getenv("ANDROID_HOME", "E:/android/sdk")) / "platforms/android-35/android.jar"
    with tempfile.TemporaryDirectory(prefix="android-parity-") as directory:
        cp = os.pathsep.join([directory, str(classes), std, str(sdk)])
        subprocess.run(["javac", "-encoding", "UTF-8", "-d", directory,
                        *map(str, (root / "probe/javastub").rglob("*.java"))], check=True)
        subprocess.run(["java", "-XX:ActiveProcessorCount=2", "-Xmx512m", "-cp", os.pathsep.join(compiler),
                        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-reflect", "-no-stdlib",
                        "-jvm-target", "17", "-classpath", cp, f"-Xfriend-paths={classes}", "-d", directory,
                        str(root / "probe/EngineParityCheck.kt")], check=True)
        subprocess.run(["java", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8", "-cp", cp,
                        "com.vmharvest.agent.engine.EngineParityCheck"], check=True)


if __name__ == "__main__":
    main()
