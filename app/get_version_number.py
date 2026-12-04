import os
import re
import subprocess

def get_version():
    try:
        output = subprocess.check_output(
            ['git', '--no-pager', 'log', '-1', '--format=%at'],
            stderr=subprocess.DEVNULL
        )
        return max(1, int(output.decode().strip()) - 1779530803)
    except Exception:
        version_file = os.path.join(os.path.dirname(__file__), 'version.txt')
        if os.path.exists(version_file):
            m = re.search(r'versionCode\s*=\s*(\d+)', open(version_file, encoding='utf-8').read())
            if m:
                return int(m.group(1))
        return 1159236

print(get_version())