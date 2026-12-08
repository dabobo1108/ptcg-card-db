#!/usr/bin/env python3
"""
自动化验收测试：验证 ptcg_cards.db 的完整性、繁转简校准质量、卡号精准查询、FTS5 卡名检索与查询性能。
"""

import sqlite3
import time
from pathlib import Path

DB_PATH = Path(__file__).parent / "output" / "ptcg_cards.db"


def run_tests() -> None:
    assert DB_PATH.exists(), f"数据库文件不存在: {DB_PATH}"
    conn = sqlite3.connect(str(DB_PATH))
    cur = conn.cursor()

    # 1. 基础数量校验
    total = cur.execute("SELECT COUNT(*) FROM cards").fetchone()[0]
    matched = cur.execute("SELECT COUNT(*) FROM cards WHERE name_zh IS NOT NULL").fetchone()[0]
    print(f"[PASS] 总卡牌数: {total}, 已对齐中文卡牌数: {matched} ({matched / max(total, 1) * 100:.1f}%)")
    assert total > 200, "卡牌总量异常偏少"
    assert matched > 50, "中文对齐数量异常偏少"

    # 2. 繁转简与术语校准检查（确保无常见未转换繁体字）
    bad_trad = cur.execute(
        """
        SELECT card_id, name_zh FROM cards
        WHERE name_zh LIKE '%寶可夢%' OR attacks_zh LIKE '%戰鬥場%' OR attacks_zh LIKE '%獎賞卡%'
        """
    ).fetchall()
    assert len(bad_trad) == 0, f"发现未校准的繁体术语: {bad_trad[:5]}"
    print("[PASS] 繁转简与简中官方术语校准检查通过（0 处残留）")

    # 3. 精准卡号查询延迟基准 (模拟 OCR 提取 'SSP 057/191' 或 'SCR 115/142')
    sample = cur.execute(
        "SELECT ptcgl_code, local_id_norm, name_en, name_zh, attacks_zh FROM cards WHERE name_zh IS NOT NULL AND attacks_zh != '' LIMIT 3"
    ).fetchall()
    assert len(sample) > 0, "未找到带中文招式的示例卡"

    t0 = time.perf_counter()
    for code, num, name_en, name_zh, attacks_zh in sample:
        row = cur.execute(
            "SELECT name_zh, attacks_zh FROM cards WHERE ptcgl_code = ? AND local_id_norm = ?",
            (code, num),
        ).fetchone()
        assert row is not None and row[0] == name_zh
        print(f"  示例卡 [{code} #{num}] {name_en} -> {name_zh} | 招式预览: {attacks_zh.splitlines()[0]}")
    elapsed_ms = (time.perf_counter() - t0) * 1000 / len(sample)
    print(f"[PASS] 卡号精准查询平均耗时: {elapsed_ms:.3f} ms")
    assert elapsed_ms < 20.0, "查询耗时超过阈值"

    # 4. FTS5 英文卡名全文搜索测试
    first_word = sample[0][2].split()[0]
    fts_rows = cur.execute(
        "SELECT c.card_id, c.name_en, c.name_zh FROM cards_fts f JOIN cards c ON f.rowid = c.rowid WHERE cards_fts MATCH ? LIMIT 5",
        (first_word,),
    ).fetchall()
    assert len(fts_rows) > 0, f"FTS5 搜索 '{first_word}' 未命中"
    print(f"[PASS] FTS5 英文卡名检索 '{first_word}' 命中 {len(fts_rows)} 条")

    # 5. 缓存表写入/读取测试
    cur.execute(
        "INSERT OR REPLACE INTO translation_cache VALUES ('hash_demo', 'End Turn', '结束回合', 'L2', 1700000000)"
    )
    cached = cur.execute(
        "SELECT translated_text FROM translation_cache WHERE source_hash = 'hash_demo'"
    ).fetchone()
    assert cached == ("结束回合",)
    cur.execute("DELETE FROM translation_cache WHERE source_hash = 'hash_demo'")
    conn.commit()
    conn.close()
    print("[PASS] L3 译文缓存表读写验收通过")


if __name__ == "__main__":
    run_tests()
