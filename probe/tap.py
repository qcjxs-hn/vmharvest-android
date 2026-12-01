"""按文本找控件并点击，比猜坐标可靠。"""
import re
import subprocess
import sys

ADB = r'E:\android\sdk\platform-tools\adb.exe'
SERIAL = '127.0.0.1:16384'


def sh(cmd):
    return subprocess.run([ADB, '-s', SERIAL, 'shell', cmd],
                          capture_output=True, text=True,
                          encoding='utf-8', errors='replace').stdout


def nodes():
    sh('uiautomator dump /sdcard/ui.xml >/dev/null 2>&1')
    xml = sh('cat /sdcard/ui.xml')
    out = []
    for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        text = m.group(1)
        if not text.strip():
            continue
        x1, y1, x2, y2 = (int(m.group(i)) for i in range(2, 6))
        out.append((text, (x1 + x2) // 2, (y1 + y2) // 2))
    return out


def tap_text(fragment):
    for text, x, y in nodes():
        if fragment in text:
            sh(f'input tap {x} {y}')
            print(f'tapped {text!r} at ({x},{y})')
            return True
    print(f'not found: {fragment}')
    return False


if __name__ == '__main__':
    if len(sys.argv) > 1 and sys.argv[1] == 'list':
        for text, x, y in nodes():
            print(f'{text!r} ({x},{y})')
    else:
        for arg in sys.argv[1:]:
            tap_text(arg)
