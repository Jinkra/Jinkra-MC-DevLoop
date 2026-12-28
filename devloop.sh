#!/bin/sh
# 不带参数打开图形控制台，带参数时等同于 python3 tools/devloop.py <参数>
home=$(cd "$(dirname "$0")" && pwd)
for python in python3 python; do
    if "$python" -c 'import sys; sys.exit(sys.version_info < (3, 9))' 2>/dev/null; then
        exec "$python" "$home/tools/devloop.py" "$@"
    fi
done
echo "需要 Python 3.9 或更高版本：Ubuntu/Debian 执行 sudo apt install python3，macOS 执行 brew install python" >&2
exit 1
