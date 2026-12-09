#!/usr/bin/env python3
"""
Track B: 从本地 ptcg_cards.db 读取目标系列卡牌（支持 16 分片并行全量测试），
并发下载官方高清英文卡图，并合成为 1280x2772 竖屏 PTCG Live 放大卡模拟画面。
"""
import argparse
import concurrent.futures
import json
import os
import sqlite3
import urllib.request
from PIL import Image


USER_AGENT = "Mozilla/5.0 (compatible; PTCGL-CI-Test/1.0)"


def select_cards(db_path: str, sets_arg: str, max_cards: int, shard_index: int = -1, shard_total: int = 1):
    conn = sqlite3.connect(db_path)
    cur = conn.cursor()
    if sets_arg.strip().upper() == "ALL":
        rows = cur.execute(
            """
            SELECT card_id, set_id, ptcgl_code, local_id, name_en, name_zh, category, zh_source
            FROM cards
            ORDER BY set_id DESC, CAST(local_id_norm AS INTEGER) ASC, card_id ASC
            """
        ).fetchall()
    else:
        set_list = [s.strip() for s in sets_arg.split(",") if s.strip()]
        placeholders = ",".join("?" for _ in set_list)
        rows = cur.execute(
            f"""
            SELECT card_id, set_id, ptcgl_code, local_id, name_en, name_zh, category, zh_source
            FROM cards
            WHERE set_id IN ({placeholders})
            ORDER BY set_id DESC, CAST(local_id_norm AS INTEGER) ASC, card_id ASC
            """,
            set_list,
        ).fetchall()
    conn.close()

    # 分片模式：将全部卡牌均匀切分为 shard_total 份，互不重叠
    if shard_index >= 0 and shard_total > 1:
        rows = [r for idx, r in enumerate(rows) if idx % shard_total == shard_index]

    if max_cards <= 0 or len(rows) <= max_cards:
        return rows

    step = len(rows) / float(max_cards)
    return [rows[int(i * step)] for i in range(max_cards)]


def build_tcgdex_image_url(set_id: str, local_id: str) -> str:
    serie = "me" if set_id.startswith("me") else "sv"
    return f"https://assets.tcgdex.net/en/{serie}/{set_id}/{local_id}/high.png"


def download_and_compose(row, out_dir: str):
    card_id, set_id, ptcgl_code, local_id, name_en, name_zh, category, zh_source = row
    url = build_tcgdex_image_url(set_id, local_id)
    raw_path = os.path.join(out_dir, f"_raw_{card_id}.png")
    out_name = f"{card_id}.jpg"
    out_path = os.path.join(out_dir, out_name)

    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            data = resp.read()
        with open(raw_path, "wb") as f:
            f.write(data)

        with Image.open(raw_path) as card_img:
            card_rgb = card_img.convert("RGB")
            canvas = Image.new("RGB", (1280, 2772), (18, 22, 30))
            target_w = 1140
            scale = target_w / float(card_rgb.width)
            target_h = int(card_rgb.height * scale)
            if target_h > 1640:
                target_h = 1640
                target_w = int(card_rgb.width * (target_h / float(card_rgb.height)))
            resized = card_rgb.resize((target_w, target_h), Image.Resampling.LANCZOS)
            paste_x = (1280 - target_w) // 2
            paste_y = 230
            canvas.paste(resized, (paste_x, paste_y))
            canvas.save(out_path, format="JPEG", quality=90)

        os.remove(raw_path)
        return {
            "file": out_name,
            "card_id": card_id,
            "set_id": set_id,
            "ptcgl_code": ptcgl_code,
            "local_id": local_id,
            "name_en": name_en or "",
            "name_zh": name_zh or "",
            "category": category or "",
            "zh_source": zh_source or "",
        }
    except Exception:
        if os.path.exists(raw_path):
            os.remove(raw_path)
        return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--db", required=True)
    parser.add_argument("--sets", default="me02,me01,sv09,sv08")
    parser.add_argument("--max-cards", type=int, default=120)
    parser.add_argument("--shard-index", type=int, default=-1)
    parser.add_argument("--shard-total", type=int, default=1)
    parser.add_argument("--out-dir", required=True)
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    rows = select_cards(args.db, args.sets, args.max_cards, args.shard_index, args.shard_total)
    print(f"Selected {len(rows)} cards (sets={args.sets}, shard={args.shard_index}/{args.shard_total})")

    manifest = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        futures = [pool.submit(download_and_compose, r, args.out_dir) for r in rows]
        for fut in concurrent.futures.as_completed(futures):
            item = fut.result()
            if item is not None:
                manifest.append(item)

    manifest.sort(key=lambda x: x["card_id"])
    manifest_path = os.path.join(args.out_dir, "manifest.json")
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, ensure_ascii=False, indent=2)
    print(f"Prepared {len(manifest)}/{len(rows)} real card frames in {args.out_dir}")


if __name__ == "__main__":
    main()
