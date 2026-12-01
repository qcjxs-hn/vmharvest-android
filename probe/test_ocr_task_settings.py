"""Device-free OCR regression. Run after compileDebugKotlin with python probe/test_ocr_task_settings.py."""
import os
from pathlib import Path
import subprocess
import tempfile


def test_ocr_task_settings():
    root = Path(__file__).resolve().parents[1]
    classes = root / "app/build/tmp/kotlin-classes/debug"
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
    stdlib = next((cache / "org.jetbrains.kotlin/kotlin-stdlib").rglob("kotlin-stdlib-2.1.10.jar"))
    classpath = os.pathsep.join(filter(None, [os.getenv("OCR_TEST_CLASSES"), str(classes), str(stdlib)]))
    fixtures = {
        "Context.java": """package android.content;
            public class Context { public Context getApplicationContext() { return this; } }""",
        "Base64.java": """package android.util;
            public class Base64 {
                public static String encodeToString(byte[] input, int flags) {
                    return java.util.Base64.getEncoder().encodeToString(input);
                }
            }""",
        "AppConfig.java": """package com.vmharvest.agent;
            public class AppConfig {
                public String getOcrMode() { return "remote"; }
                public String getOcrUrl() { return "http://unused"; }
                public int getOcrTimeoutMs() { return 30000; }
                public boolean getOcrFallbackToEmbedded() { return true; }
            }""",
        "EmbeddedOcr.java": """package com.vmharvest.agent;
            public class EmbeddedOcr {
                public static final Companion Companion = new Companion();
                public static class Companion {
                    public EmbeddedOcr get(android.content.Context c) { return new EmbeddedOcr(); }
                }
                public java.util.List<OcrClient.Block> recognize(byte[] png) {
                    return java.util.List.of(new OcrClient.Block("embedded", 0, 0, 1, 1));
                }
            }""",
    }
    with tempfile.TemporaryDirectory() as directory:
        work = Path(directory)
        sources = list((root / "probe/javastub").rglob("*.java"))
        for filename, definition in fixtures.items():
            source = work / filename
            source.write_text(definition, encoding="utf-8")
            sources.append(source)
        sources.append(root / "probe/ocr/OcrTaskSettingsCheck.java")
        subprocess.run(["javac", "-encoding", "UTF-8", "-cp", classpath, "-d", directory, *sources], check=True)
        subprocess.run(["java", "-cp", directory + os.pathsep + classpath, "OcrTaskSettingsCheck"], check=True)


if __name__ == "__main__":
    test_ocr_task_settings()
