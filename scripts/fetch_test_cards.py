#!/usr/bin/env python3
"""
Track B: 从本地 ptcg_cards.db 读取目标系列卡牌，并发下载官方高清英文卡图，
并合成为 1280x2772 竖屏 PTCG Live 放大卡模拟画面，推送至 Android 14 模拟器进行真机 OCR + 翻译全量质检。
"""
import argparse
import concurrent.futures
import json
import os
import sqlite3
import urllib.request
from PIL import Image


USER_AGENT = "Mozilla/5.0 (compatible; PTCGL-CI-Test/1.0)"


def select_cards(db_path: str, sets_arg: str, max_cards: int):
    conn = sqlite3.connect(db_path)
    cur = conn.cursor()
    if sets_arg.strip().upper() == "ALL":
        rows = cur.execute(
            """
            SELECT card_id, set_id, ptcgl_code, local_id, name_en, name_zh, category, zh_source
            FROM cards
            ORDER BY set_id DESC, CAST(local_id_norm AS INTEGER) ASC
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
            ORDER BY set_id DESC, CAST(local_id_norm AS INTEGER) ASC
            """,
            set_list,
        ).fetchall()
    conn.close()

    if len(rows) <= max_cards:
        return rows

    # 均匀抽样覆盖普通卡、训练家、ex 和尾部高稀有度异画全图卡
    step = len(rows) / float(max_cards)
    sampled = [rows[int(i * step)] for i in range(max_cards)]
    return sampled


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

        # 合成为真实 1280x2772 竖屏放大卡画面（卡牌位于 x=64..1216, y=220..1860，底部留白模拟状态栏）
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
            canvas.save(out_path, format="JPEG", quality=92)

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
    except Exception as e:
        if os.path.exists(raw_path):
            os.remove(raw_path)
        return None


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--db", required=True)
    parser.add_argument("--sets", default="me02,me01,sv09,sv08")
    parser.add_argument("--max-cards", type=int, default=120)
    parser.add_argument("--out-dir", required=True)
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    rows = select_cards(args.db, args.sets, args.max_cards)
    print(f"Selected {len(rows)} cards from sets={args.sets} (max={args.max_cards})")

    manifest = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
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
