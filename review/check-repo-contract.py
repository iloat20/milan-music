#!/usr/bin/env python3
"""仓库契约断言：把 README 里可机械核对的部分变成退出码。

用法：
    python3 review/check-repo-contract.py --root .
    python3 review/check-repo-contract.py --root . --verbose

退出码：0 = 全部通过；1 = 有契约被违反。

这里只放“机器能判定的不变量”。产品意图、架构取舍与历史原因不进来；它们留在
README/review 里，由人阅读。每新增一条检查，就应删除 README 中对应的说明文字，
否则同一事实有两个会漂移的副本。
"""

import argparse
import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

CJK = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"
TOOLS_NS = "{http://schemas.android.com/tools}"
FORBIDDEN_PERMISSIONS = (
    "android.permission.INTERNET",
    "android.permission.ACCESS_NETWORK_STATE",
)
MIN_TEST_ANNOTATIONS = 300
TOOLCHAIN_FLOORS = (
    ("gradle/libs.versions.toml", r'agp\s*=\s*"([^"]+)"', "AGP", (9, 5, 3)),
    ("gradle/libs.versions.toml", r'kotlin\s*=\s*"([^"]+)"', "Kotlin", (2, 5, 0)),
    ("gradle/wrapper/gradle-wrapper.properties", r"gradle-(\d+\.\d+\.\d+)-bin\.zip", "Gradle", (9, 9, 3)),
)
BUILD_MARKERS = (
    (r'namespace\s*=\s*"com\.milan\.music"', 'namespace = "com.milan.music"'),
    (r'applicationId\s*=\s*"com\.milan\.music"', 'applicationId = "com.milan.music"'),
    (r"compileSdk\s*=\s*37\b", "compileSdk = 37"),
    (r"compileSdkMinor\s*=\s*2\b", "compileSdkMinor = 2"),
    (r"minSdk\s*=\s*26\b", "minSdk = 26"),
    (r"targetSdk\s*=\s*37\b", "targetSdk = 37"),
    (r'applicationIdSuffix\s*=\s*"\.debug"', 'applicationIdSuffix = ".debug"'),
    (r'abiFilters\s*\+=\s*"arm64-v8a"', 'abiFilters += "arm64-v8a"'),
)


def strip_kotlin_comments(text):
    """Remove // and /* */ comments while preserving string literals.

    A full Kotlin lexer is overkill; this handles the forms used in this repo:
    line comments, nested-free block comments, normal strings, char literals and
    raw strings. The returned text keeps code and string contents, so CJK inside
    a hardcoded UI string is still visible.
    """
    out = []
    i = 0
    state = "code"
    while i < len(text):
        ch = text[i]
        nxt = text[i + 1] if i + 1 < len(text) else ""
        if state == "code":
            if ch == "/" and nxt == "/":
                state = "line"
                out.append("  ")
                i += 2
                continue
            if ch == "/" and nxt == "*":
                state = "block"
                out.append("  ")
                i += 2
                continue
            if ch == '"' and text[i:i + 3] == '"""':
                state = "raw"
                out.append('"""')
                i += 3
                continue
            if ch == '"':
                state = "string"
                out.append(ch)
                i += 1
                continue
            if ch == "'":
                state = "char"
                out.append(ch)
                i += 1
                continue
            out.append(ch)
            i += 1
            continue
        if state == "line":
            if ch == "\n":
                state = "code"
                out.append("\n")
            else:
                out.append(" ")
            i += 1
            continue
        if state == "block":
            if ch == "*" and nxt == "/":
                state = "code"
                out.append("  ")
                i += 2
                continue
            out.append("\n" if ch == "\n" else " ")
            i += 1
            continue
        if state == "raw":
            if text[i:i + 3] == '"""':
                state = "code"
                out.append('"""')
                i += 3
                continue
            out.append(ch)
            i += 1
            continue
        if state == "string":
            out.append(ch)
            if ch == "\\" and nxt:
                out.append(nxt)
                i += 2
                continue
            if ch == '"':
                state = "code"
            i += 1
            continue
        if state == "char":
            out.append(ch)
            if ch == "\\" and nxt:
                out.append(nxt)
                i += 2
                continue
            if ch == "'":
                state = "code"
            i += 1
            continue
    return "".join(out)


def cjk_violations(root):
    errors = []
    for path in sorted((root / "app/src/main/java").rglob("*.kt")):
        text = path.read_text(encoding="utf-8", errors="replace")
        for number, line in enumerate(strip_kotlin_comments(text).splitlines(), 1):
            if CJK.search(line):
                errors.append(f"{path.relative_to(root)}:{number}: 主代码出现中文字面量：{line.strip()}")
    return errors


def local_targets(text):
    """Return README local file targets from markdown and HTML image links."""
    targets = []
    for match in re.finditer(r"!\[[^\]]*\]\(([^)\s]+)\)", text):
        targets.append(match.group(1))
    for match in re.finditer(r"\[[^\]]+\]\(([^)\s]+)\)", text):
        targets.append(match.group(1))
    for match in re.finditer(r'<img[^>]+src=["\']([^"\']+)["\']', text, re.I):
        targets.append(match.group(1))
    return targets


def missing_readme_targets(root):
    readme = root / "README.md"
    if not readme.is_file():
        return ["README.md 不存在"]
    errors = []
    for target in local_targets(readme.read_text(encoding="utf-8", errors="replace")):
        if target.startswith(("http://", "https://", "mailto:", "#")):
            continue
        clean = target.split("#", 1)[0].split("?", 1)[0]
        if clean and not (root / clean).exists():
            errors.append(f"README.md 指向不存在的本地文件：{target}")
    return errors


def permission_errors(root):
    manifest = root / "app/src/main/AndroidManifest.xml"
    if not manifest.is_file():
        return ["找不到 app/src/main/AndroidManifest.xml"]
    try:
        tree = ET.parse(manifest)
    except ET.ParseError as error:
        return [f"AndroidManifest.xml 无法解析：{error}"]
    errors = []
    seen = {
        element.get(ANDROID_NS + "name"): element.get(TOOLS_NS + "node")
        for element in tree.getroot().findall("uses-permission")
    }
    for name in FORBIDDEN_PERMISSIONS:
        if seen.get(name) != "remove":
            errors.append(f"manifest 必须用 tools:node=\"remove\" 移除 {name}")
    return errors


def build_errors(root):
    path = root / "app/build.gradle.kts"
    if not path.is_file():
        return ["找不到 app/build.gradle.kts"]
    text = path.read_text(encoding="utf-8", errors="replace")
    return [f"app/build.gradle.kts 缺少约束：{label}" for pattern, label in BUILD_MARKERS if not re.search(pattern, text)]


def test_count_errors(root):
    test_dir = root / "app/src/test"
    if not test_dir.is_dir():
        return ["找不到 app/src/test"]
    count = 0
    for path in test_dir.rglob("*.kt"):
        count += len(re.findall(r"@Test\b", path.read_text(encoding="utf-8", errors="replace")))
    if count < MIN_TEST_ANNOTATIONS:
        return [f"JVM 用例数 {count} 低于下限 {MIN_TEST_ANNOTATIONS}"]
    return []


def version_tuple(value):
    parts = [int(part) for part in re.findall(r"\d+", value)[:3]]
    while len(parts) < 3:
        parts.append(0)
    return tuple(parts)


def toolchain_errors(root):
    errors = []
    for relative, pattern, label, floor in TOOLCHAIN_FLOORS:
        path = root / relative
        if not path.is_file():
            errors.append(f"找不到 {relative}")
            continue
        match = re.search(pattern, path.read_text(encoding="utf-8", errors="replace"))
        if not match:
            errors.append(f"{relative} 中找不到 {label} 版本")
            continue
        actual = version_tuple(match.group(1))
        if actual < floor:
            errors.append(f"{label} {match.group(1)} 低于工具链下限 {'.'.join(map(str, floor))}")
    return errors


def tooling_errors(root):
    required = (
        "review/check-shipped-permissions.py",
        "review/test_check_repo_contract.py",
    )
    return [f"缺少工具文件：{path}" for path in required if not (root / path).is_file()]


def ci_errors(root):
    path = root / ".github/workflows/ci.yml"
    if not path.is_file():
        return ["找不到 .github/workflows/ci.yml"]
    text = path.read_text(encoding="utf-8", errors="replace")
    if "review/check-repo-contract.py" not in text:
        return ["CI 未执行 review/check-repo-contract.py"]
    return []


def check(root, verbose=False):
    root = root.resolve()
    errors = []
    errors += cjk_violations(root)
    errors += missing_readme_targets(root)
    errors += permission_errors(root)
    errors += build_errors(root)
    errors += test_count_errors(root)
    errors += toolchain_errors(root)
    errors += tooling_errors(root)
    errors += ci_errors(root)
    if errors:
        for error in errors:
            print(f"::error::{error}" if _in_actions() else error, file=sys.stderr)
        return 1
    if verbose:
        print("契约通过：README 本地链接、无网络权限、构建配置、工具链下限、JVM 用例下限、CI 接线、主代码无中文字面量")
    return 0


def _in_actions():
    import os
    return os.environ.get("GITHUB_ACTIONS") == "true"


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", default=".", help="仓库根目录")
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)
    return check(Path(args.root), args.verbose)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
