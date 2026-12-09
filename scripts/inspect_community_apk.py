#!/usr/bin/env python3
"""
Track A: 拆解社区服 pokemontcgl-1.44.0-r131.apk 的目录结构与汉化机制，
导出供分析的轻量报告与文本/配置类汉化样本（跳过大体积二进制资源）。
"""
import os
import re
import sys
import zipfile


INTERESTING_PATTERNS = re.compile(
    r"(zh|cn|chs|cht|chinese|hans|hant|loc|lang|i18n|trans|bepinex|xunity|il2cpp|"
    r"catalog|string|text|font|patch|mod|hook|config|manifest|assets/bin/data)",
    re.IGNORECASE,
)
EXTRACTABLE_EXTS = {".json", ".txt", ".cfg", ".ini", ".xml", ".csv", ".tsv", ".yml", ".yaml", ".properties"}


def main():
    if len(sys.argv) < 3:
        print("Usage: inspect_community_apk.py <apk_path> <output_dir>")
        sys.exit(1)

    apk_path = sys.argv[1]
    out_dir = sys.argv[2]
    os.makedirs(out_dir, exist_ok=True)
    extract_dir = os.path.join(out_dir, "r131_extracted_configs")
    os.makedirs(extract_dir, exist_ok=True)

    report_path = os.path.join(out_dir, "r131_structure_report.txt")
    if not os.path.exists(apk_path):
        with open(report_path, "w", encoding="utf-8") as f:
            f.write(f"[SKIP] APK not found at {apk_path}\n")
        print(f"APK not found: {apk_path}")
        return

    size_mb = os.path.getsize(apk_path) / (1024 * 1024)
    lines = [
        f"APK Path: {apk_path}",
        f"APK Size: {size_mb:.2f} MB",
        "",
    ]

    extracted_count = 0
    with zipfile.ZipFile(apk_path, "r") as zf:
        infos = sorted(zf.infolist(), key=lambda i: i.filename)
        lines.append(f"Total entries in APK: {len(infos)}")

        # 1. Native ABIs & libraries
        libs = [i for i in infos if i.filename.startswith("lib/")]
        lines.append("\n=== Native Libraries (lib/) ===")
        for i in libs:
            lines.append(f"  {i.filename} ({i.file_size / 1024:.1f} KB)")

        # 2. Top-level & assets summary
        assets = [i for i in infos if i.filename.startswith("assets/")]
        lines.append(f"\n=== Assets ({len(assets)} files, showing first 150) ===")
        for i in assets[:150]:
            lines.append(f"  {i.filename} ({i.file_size / 1024:.1f} KB)")

        # 3. Localization / Modding clues
        clues = [i for i in infos if INTERESTING_PATTERNS.search(i.filename)]
        lines.append(f"\n=== Localization / Mod Clues ({len(clues)} matches, showing first 200) ===")
        for i in clues[:200]:
            lines.append(f"  {i.filename} ({i.file_size / 1024:.1f} KB)")

            ext = os.path.splitext(i.filename)[1].lower()
            if (
                ext in EXTRACTABLE_EXTS
                and 0 < i.file_size <= 512 * 1024
                and extracted_count < 40
                and not i.filename.startswith("res/")
            ):
                safe_name = i.filename.replace("/", "__")
                target = os.path.join(extract_dir, safe_name)
                try:
                    data = zf.read(i.filename)
                    # Skip binary Android AXML except noting it
                    if data[:4] == b"\x03\x00\x08\x00":
                        continue
                    with open(target, "wb") as out_f:
                        out_f.write(data)
                    extracted_count += 1
                except Exception:
                    pass

        lines.append(f"\nExtracted {extracted_count} text/config localization sample files to r131_extracted_configs/")

    with open(report_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    print(f"Wrote {report_path} (extracted {extracted_count} config samples)")


if __name__ == "__main__":
    main()
