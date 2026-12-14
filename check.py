#!/usr/bin/env python3
"""
Check Termux Python & pip dependencies.
Chỉ đọc metadata, không tải .deb.
"""

import os
import sys
import urllib.request
from collections import defaultdict

# ---------- Config ----------
ARCH = "aarch64"
REPO_BASE = "https://packages.termux.dev/apt/termux-main"
PACKAGES_URL = f"{REPO_BASE}/dists/stable/main/binary-{ARCH}/Packages"
WORK_DIR = os.path.join(os.getcwd(), "_termux_check")
INDEX_FILE = os.path.join(WORK_DIR, "Packages")
ROOT_PACKAGES = ["python", "python-pip"]

# ---------- Colors ----------
G = "\033[0;32m"; R = "\033[0;31m"; Y = "\033[0;33m"
C = "\033[0;36m"; B = "\033[1m"; N = "\033[0m"


def download_index():
    os.makedirs(WORK_DIR, exist_ok=True)
    if os.path.exists(INDEX_FILE) and os.path.getsize(INDEX_FILE) > 0:
        return
    print("📥 Tải Packages index...")
    urllib.request.urlretrieve(PACKAGES_URL, INDEX_FILE)
    print(f"✅ Đã tải: {os.path.getsize(INDEX_FILE) / 1024 / 1024:.1f} MB")


def parse_packages():
    """Parse Debian Packages file → dict {name: {...fields}}"""
    packages = {}
    current = {}
    with open(INDEX_FILE, "r", encoding="utf-8", errors="ignore") as f:
        for line in f:
            line = line.rstrip("\r\n")
            if line == "":
                if "Package" in current:
                    packages[current["Package"]] = current
                current = {}
                continue
            if ": " in line:
                k, _, v = line.partition(": ")
                current[k.strip()] = v.strip()
    if "Package" in current:
        packages[current["Package"]] = current
    return packages


def clean_deps(dep_str):
    """Parse Depends string → list of package names"""
    if not dep_str:
        return []
    # Bỏ version constraints trong ()
    import re
    dep_str = re.sub(r"\([^)]*\)", "", dep_str)
    # Alternatives dùng | → lấy tất cả
    dep_str = dep_str.replace("|", ",")
    # Split bởi dấu phẩy
    deps = [d.strip() for d in dep_str.split(",")]
    return [d for d in deps if d]


def resolve_recursive(packages, roots):
    """BFS qua dependencies"""
    seen = set()
    queue = list(roots)
    order = []
    while queue:
        pkg = queue.pop(0)
        if pkg in seen:
            continue
        seen.add(pkg)
        if pkg not in packages:
            continue
        order.append(pkg)
        deps = clean_deps(packages[pkg].get("Depends", ""))
        for d in deps:
            if d not in seen:
                queue.append(d)
    return order


def print_tree(packages, pkg, depth, printed):
    """In cây phụ thuộc (đệ quy)"""
    if pkg not in packages:
        return
    indent = "  " * depth
    info = packages[pkg]
    v = info.get("Version", "?")
    s = info.get("Installed-Size", "?")
    size_kb = f"{s}KB" if s.isdigit() else "?"

    if depth == 0:
        print(f"{indent}{B}{C}📦 {pkg}{N}  (v{v}, {size_kb})")
    else:
        marker = "├─" if pkg not in printed else "↻"
        print(f"{indent}{G}{marker}{N} {pkg}  (v{v}, {size_kb})")
    printed.add(pkg)

    deps = clean_deps(info.get("Depends", ""))
    for d in deps:
        print_tree(packages, d, depth + 1, printed)


def main():
    print("=" * 50)
    print(f"{B}🔍 CHECK TERMUX PYTHON & PIP{N}")
    print("=" * 50)
    print(f"📐 Arch:  {ARCH}")
    print(f"🌐 Repo:  {REPO_BASE}")
    print()

    download_index()
    print(f"✅ Index: {os.path.getsize(INDEX_FILE) / 1024 / 1024:.1f} MB")
    print()

    print("🔍 Parse metadata...")
    packages = parse_packages()
    print(f"✅ Đã parse {len(packages)} gói")
    print()

    # Kiểm tra gói gốc
    for pkg in ROOT_PACKAGES:
        if pkg not in packages:
            print(f"{R}❌ Không có gói '{pkg}' trong repo{N}")

    # Resolve
    print("=" * 50)
    print(f"{B}🌳 DEPENDENCY TREE{N}")
    print("=" * 50)
    print()

    for root in ROOT_PACKAGES:
        if root in packages:
            print_tree(packages, root, 0, set())
            print()

    # Resolve tất cả để lấy full list
    all_pkgs = resolve_recursive(packages, [p for p in ROOT_PACKAGES if p in packages])

    # Summary
    print("=" * 50)
    print(f"{B}📊 SUMMARY{N}")
    print("=" * 50)
    print()

    total_size = 0
    print(f"{'Package':<35} {'Version':<20} {'Size(KB)':<12}")
    print(f"{'-------':<35} {'-------':<20} {'--------':<12}")

    for pkg in sorted(all_pkgs):
        info = packages[pkg]
        v = info.get("Version", "?")
        s = info.get("Installed-Size", "?")
        print(f"{pkg:<35} {v:<20} {s:<12}")
        if s.isdigit():
            total_size += int(s)

    print()
    print(f"{B}Tổng: {len(all_pkgs)} gói, ~{total_size} KB (~{total_size/1024:.1f} MB){N}")
    print()

    # URLs
    print("=" * 50)
    print(f"{B}🌐 DOWNLOAD URLs{N}")
    print("=" * 50)
    print()

    for pkg in sorted(all_pkgs):
        filename = packages[pkg].get("Filename", "")
        if filename:
            print(f"  {REPO_BASE}/{filename}")

    print()

    # Missing/system deps
    print("=" * 50)
    print(f"{B}⚠️  SYSTEM / MISSING{N}")
    print("=" * 50)
    print()

    all_deps = set()
    for pkg in all_pkgs:
        for d in clean_deps(packages[pkg].get("Depends", "")):
            if d not in packages:
                all_deps.add(d)

    if all_deps:
        for d in sorted(all_deps):
            print(f"  {Y}⏭{N} {d}")
    else:
        print("  (không có)")
    print()

    print("=" * 50)
    print(f"{G}✅ Done{N}")
    print("=" * 50)


if __name__ == "__main__":
    main()
