import re
import subprocess
import sys

ADB = r'E:\android\sdk\platform-tools\adb.exe'
SERIAL = '127.0.0.1:16384'


def sh(command):
    return subprocess.run([ADB, '-s', SERIAL, 'shell', command],
                          capture_output=True, text=True, encoding='utf-8', errors='replace').stdout


def dump_texts():
    sh('uiautomator dump /sdcard/ui.xml >/dev/null 2>&1')
    xml = sh('cat /sdcard/ui.xml')
    return [t for t in re.findall(r'text="([^"]*)"', xml) if t.strip()]


if __name__ == '__main__':
    for line in dump_texts():
        print(line)
