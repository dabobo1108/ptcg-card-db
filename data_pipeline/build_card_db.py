#!/usr/bin/env python3
"""
Pokémon TCG Live 中英卡牌数据库全自动构建管线 v3.0 (build_card_db.py)

专为 GitHub Actions 无人值守自动更新设计：
- 默认开启自动发现模式：运行时直接向 TCGdex API 查询最新全量系列列表，
  自动纳入所有朱紫（sv*）、Mega（me*）及未来新世代系列，无需人工修改代码。
- 自动递增 db_version（基于 YYYYMMDD 时间戳），保证手机端随时识别为最新版本。
"""

from __future__ import annotations

import argparse
import concurrent.futures
import datetime
import json
import re
import sqlite3
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

try:
    from opencc import OpenCC
except ImportError:
    OpenCC = None  # type: ignore

USER_AGENT = (
    "Mozilla/5.0 (compatible; Google-Agent; "
    "+https://developers.google.com/crawling/docs/crawlers-fetchers/google-agent)"
)
TCGDEX_BASE = "https://api.tcgdex.net/v2"

# 已知系列官方 3 字母码映射；未来新系列未列出的自动回退为大写 ID
PTCGL_SET_CODE_MAP: Dict[str, str] = {
    "sv01": "SVI", "sv02": "PAL", "sv03": "OBF", "sv03.5": "MEW",
    "sv04": "PAR", "sv04.5": "PAF", "sv05": "TEF", "sv06": "TWM",
    "sv06.5": "SFA", "sv07": "SCR", "sv08": "SSP", "sv08.5": "PRE",
    "sv09": "JTG", "sv10": "DRI", "sv10.5b": "BLK", "sv10.5w": "WHT",
    "svp": "SVP", "sve": "SVE",
    "me01": "MEG", "me02": "PHF", "me02.5": "ASH", "me03": "PFO",
    "me04": "CHR", "me05": "PBK", "me06": "DLR", "mep": "MEP", "mee": "MEE",
}

STAPLE_TRAINER_ENERGY_ZH: Dict[str, Tuple[str, str]] = {
    "ultra ball": ("高级球", "这张卡必须将自己的2张手牌丢弃才可使用。从自己的牌库选择1张宝可梦卡，在给对手看过后加入手牌。并且重洗牌库。"),
    "nest ball": ("巢穴球", "从自己的牌库选择1张基础宝可梦卡，放置于备战区。并且重洗牌库。"),
    "buddy buddy poffin": ("仲夏宝芬", "从自己的牌库选择最多2张HP为70以下的基础宝可梦卡，放置于备战区。并且重洗牌库。"),
    "iono": ("奇树", "双方玩家各自将手牌全部翻面并重洗，放回牌库下方。然后，各自从牌库抽出与自己剩余奖赏卡张数相同数量的卡。"),
    "boss s orders": ("老大的指令", "选择对手的1只备战宝可梦，与战斗宝可梦互换。"),
    "professor s research": ("博士的研究", "将自己的手牌全部丢弃，从牌库抽出7张卡。"),
    "arven": ("派帕", "从自己的牌库选择物品卡与宝可梦道具卡各1张，在给对手看过后加入手牌。并且重洗牌库。"),
    "super rod": ("厉害钓竿", "从自己的弃牌区选择宝可梦卡与基本能量卡合计最多3张，在给对手看过后放回牌库并重洗。"),
    "night stretcher": ("夜晚担架", "从自己的弃牌区选择1张宝可梦卡或基本能量卡，在给对手看过后加入手牌。"),
    "earthen vessel": ("大地之器", "这张卡必须将自己的1张手牌丢弃才可使用。从自己的牌库选择最多2张基本能量卡，在给对手看过后加入手牌。并且重洗牌库。"),
    "counter catcher": ("反击捕捉器", "这张卡只有在自己剩余奖赏卡的张数比对手多时才可使用。选择对手的1只备战宝可梦，与战斗宝可梦互换。"),
    "prime catcher": ("主要捕捉器（ACE SPEC）", "选择对手的1只备战宝可梦，与战斗宝可梦互换。然后，将自己的战斗宝可梦与备战宝可梦互换。"),
    "switch": ("宝可梦交替", "将自己的战斗宝可梦与备战宝可梦互换。"),
    "rare candy": ("神奇糖果", "从自己的手牌选择1张可从自己场上的基础宝可梦进化而成的2阶进化宝可梦卡，跳过1阶进化直接放置于该基础宝可梦身上完成进化。"),
    "pokegear 3 0": ("宝可齿轮3.0", "查看自己牌库上方7张卡。从中选择1张支持者卡，在给对手看过后加入手牌。将剩余卡放回牌库并重洗。"),
    "energy switch": ("能量转移", "选择自己场上宝可梦身上附着的1个基本能量，改附于自己的另1只宝可梦身上。"),
    "superior energy retrieval": ("超级能量回收", "这张卡必须将自己的2张手牌丢弃才可使用。从自己的弃牌区选择最多4张基本能量卡加入手牌。"),
    "pal pad": ("朋友手册", "从自己的弃牌区选择最多2张支持者卡，在给对手看过后放回牌库并重洗。"),
    "technical machine evolution": ("招式学习器：进化", "附有这张卡的宝可梦可使用招式【进化】[无]：从牌库选择最多2只备战宝可梦的进化卡完成进化并重洗牌库。回合结束时丢弃此卡。"),
    "bravery charm": ("勇气护符", "附有这张卡的基础宝可梦的最大HP增加50。"),
    "rescue board": ("紧急滑板", "附有这张卡的宝可梦撤退所需的能量减少1个；若剩余HP在30以下，撤退所需能量全部消除。"),
    "crispin": ("赤松", "从牌库选择最多2张不同属性的基本能量卡，1张加入手牌，另1张附于自己的宝可梦身上并重洗牌库。"),
    "judge": ("裁判", "双方玩家各自将手牌放回牌库并重洗，然后各自从牌库抽出4张卡。"),
    "basic grass energy": ("基本草能量", "提供1个[草]能量。"),
    "basic fire energy": ("基本火能量", "提供1个[火]能量。"),
    "basic water energy": ("基本水能量", "提供1个[水]能量。"),
    "basic lightning energy": ("基本雷能量", "提供1个[雷]能量。"),
    "basic psychic energy": ("基本超能量", "提供1个[超]能量。"),
    "basic fighting energy": ("基本斗能量", "提供1个[斗]能量。"),
    "basic darkness energy": ("基本恶能量", "提供1个[恶]能量。"),
    "basic metal energy": ("基本钢能量", "提供1个[钢]能量。"),
}

# 自动忽略过老的复古/非标准时代前缀（保留朱紫 sv*、Mega me*、剑盾后期 swsh12* 以及所有未来新世代）
LEGACY_EN_PREFIXES = (
    "base", "gym", "neo", "ecard", "ex", "dp", "pl", "hgss", "col",
    "bw", "xy", "sm", "pop", "tk", "mcd", "fut", "cel", "det",
    "swsh1", "swsh2", "swsh3", "swsh4", "swsh5", "swsh6", "swsh7", "swsh8", "swsh9", "swsh10", "swsh11",
    "a1", "a2", "a3", "p-a",  # 排除 TCG Pocket 专属系列
)


def fetch_json(url: str, retries: int = 3, timeout: int = 15) -> Optional[Any]:
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except (urllib.error.URLError, TimeoutError, json.JSONDecodeError):
            if attempt == retries - 1:
                return None
            time.sleep(0.4 * (attempt + 1))
    return None


def discover_modern_sets() -> Tuple[List[str], List[str], List[str]]:
    """自动从 TCGdex API 发现当前所有现代标准赛制及未来新系列"""
    en_raw = fetch_json(f"{TCGDEX_BASE}/en/sets") or []
    en_sets: List[str] = []
    for s in en_raw:
        sid = str(s.get("id") or "")
        low = sid.lower()
        if not low:
            continue
        # 明确纳入 sv* / me* / swsh12* 及未来新世代（排除早期复古和 TCG Pocket）
        if low.startswith(("sv", "me", "swsh12")) or (
            not any(low.startswith(p) for p in LEGACY_EN_PREFIXES)
            and re.match(r"^[a-z]{2,4}\d", low)
        ):
            en_sets.append(sid)

    tw_raw = fetch_json(f"{TCGDEX_BASE}/zh-tw/sets") or []
    tw_sets = [
        str(s["id"]) for s in tw_raw
        if str(s.get("id", "")).upper().startswith(("SV", "M", "S12"))
    ]

    cn_raw = fetch_json(f"{TCGDEX_BASE}/zh-cn/sets") or []
    cn_sets = [
        str(s["id"]) for s in cn_raw
        if str(s.get("id", "")).upper().startswith(("SV", "M", "CSV", "CS"))
    ]
    return en_sets, tw_sets, cn_sets


class ZhNormalizer:
    def __init__(self, glossary_path: Path) -> None:
        self.cc = OpenCC("tw2sp") if OpenCC is not None else None
        self.corrections: Dict[str, str] = {}
        self.energy_symbols: Dict[str, str] = {}
        if glossary_path.exists():
            data = json.loads(glossary_path.read_text(encoding="utf-8"))
            self.corrections = data.get("tw_to_cn_corrections", {})
            self.energy_symbols = data.get("energy_symbols", {})
        self.sorted_corrections = sorted(
            self.corrections.items(), key=lambda kv: len(kv[0]), reverse=True
        )

    def normalize(self, text: Optional[str]) -> Optional[str]:
        if not text:
            return text
        out = text
        for src, dst in self.sorted_corrections:
            out = out.replace(src, dst)
        if self.cc is not None:
            out = self.cc.convert(out)
        for sym, cn_sym in self.energy_symbols.items():
            out = out.replace(sym, cn_sym)
        return out.strip()


def normalize_attack_damages(attacks: Optional[List[Dict[str, Any]]]) -> Tuple[str, ...]:
    if not attacks:
        return ()
    return tuple(str(a.get("damage", "") or "").strip() for a in attacks)


def make_strict_fingerprint(card: Dict[str, Any]) -> Optional[Tuple[Any, ...]]:
    category = (card.get("category") or "").lower()
    if category == "pokemon":
        dex = tuple(card.get("dexId") or [])
        if not dex:
            return None
        return (
            "pokemon", dex, card.get("hp") or 0,
            tuple(sorted(card.get("types") or [])),
            normalize_attack_damages(card.get("attacks")),
            (card.get("illustrator") or "").strip().lower(),
        )
    if category == "trainer":
        illustrator = (card.get("illustrator") or "").strip().lower()
        reg = (card.get("regulationMark") or "").strip().upper()
        trainer_type = (card.get("trainerType") or "").strip().lower()
        if not illustrator:
            return None
        return ("trainer", trainer_type, reg, illustrator)
    return None


def make_relaxed_fingerprint(card: Dict[str, Any]) -> Optional[Tuple[Any, ...]]:
    category = (card.get("category") or "").lower()
    if category == "pokemon":
        dex = tuple(card.get("dexId") or [])
        if not dex:
            return None
        return (
            "pokemon", dex, card.get("hp") or 0,
            tuple(sorted(card.get("types") or [])),
            normalize_attack_damages(card.get("attacks")),
        )
    return None


def format_abilities(abilities: Optional[List[Dict[str, Any]]], norm: Optional[ZhNormalizer] = None) -> str:
    if not abilities:
        return ""
    lines = []
    for ab in abilities:
        name = ab.get("name") or ""
        effect = ab.get("effect") or ""
        if norm:
            name = norm.normalize(name) or ""
            effect = norm.normalize(effect) or ""
        lines.append(f"【特性】{name}：{effect}" if norm else f"[Ability] {name}: {effect}")
    return "\n".join(lines)


def format_attacks(attacks: Optional[List[Dict[str, Any]]], norm: Optional[ZhNormalizer] = None) -> str:
    if not attacks:
        return ""
    lines = []
    for atk in attacks:
        cost = "/".join(atk.get("cost") or [])
        name = atk.get("name") or ""
        dmg = str(atk.get("damage") or "")
        effect = atk.get("effect") or ""
        if norm:
            name = norm.normalize(name) or ""
            effect = norm.normalize(effect) or ""
            cost = (
                cost.replace("Grass", "草").replace("Fire", "火").replace("Water", "水")
                .replace("Lightning", "雷").replace("Psychic", "超").replace("Fighting", "斗")
                .replace("Darkness", "恶").replace("Metal", "钢").replace("Dragon", "龙")
                .replace("Colorless", "无")
            )
        header = f"[{cost}] {name}" + (f" ({dmg})" if dmg else "")
        lines.append(f"{header}\n{effect}" if effect else header)
    return "\n\n".join(lines)


def fetch_cards_for_sets(lang: str, set_ids: List[str], max_workers: int = 32) -> List[Dict[str, Any]]:
    card_urls: List[str] = []

    def _fetch_set(sid: str) -> Optional[Dict[str, Any]]:
        return fetch_json(f"{TCGDEX_BASE}/{lang}/sets/{sid}")

    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        for set_data in pool.map(_fetch_set, set_ids):
            if not set_data or not set_data.get("cards"):
                continue
            for c in set_data["cards"]:
                cid = c.get("id")
                if cid:
                    card_urls.append(f"{TCGDEX_BASE}/{lang}/cards/{cid}")

    print(f"  [{lang}] 待拉取卡牌详情共 {len(card_urls)} 张...")
    results: List[Dict[str, Any]] = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=max_workers) as pool:
        for item in pool.map(fetch_json, card_urls):
            if item:
                results.append(item)
    return results


def init_sqlite_db(db_path: Path) -> sqlite3.Connection:
    if db_path.exists():
        db_path.unlink()
    db_path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(db_path))
    conn.executescript(
        """
        PRAGMA journal_mode = OFF;
        PRAGMA synchronous = OFF;
        CREATE TABLE cards (
            card_id TEXT PRIMARY KEY,
            set_id TEXT NOT NULL,
            ptcgl_code TEXT NOT NULL,
            local_id TEXT NOT NULL,
            local_id_norm TEXT NOT NULL,
            name_en TEXT NOT NULL,
            name_en_norm TEXT NOT NULL,
            name_zh TEXT,
            category TEXT,
            hp INTEGER,
            types TEXT,
            regulation_mark TEXT,
            abilities_en TEXT,
            attacks_en TEXT,
            effect_en TEXT,
            abilities_zh TEXT,
            attacks_zh TEXT,
            effect_zh TEXT,
            zh_source TEXT,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX idx_cards_code_num ON cards(ptcgl_code, local_id_norm);
        CREATE INDEX idx_cards_name_norm ON cards(name_en_norm);
        CREATE INDEX idx_cards_local_num ON cards(local_id_norm);
        CREATE VIRTUAL TABLE cards_fts USING fts5(
            card_id UNINDEXED, name_en, ptcgl_code, local_id_norm,
            content='cards', content_rowid='rowid'
        );
        CREATE TRIGGER cards_ai AFTER INSERT ON cards BEGIN
            INSERT INTO cards_fts(rowid, card_id, name_en, ptcgl_code, local_id_norm)
            VALUES (new.rowid, new.card_id, new.name_en, new.ptcgl_code, new.local_id_norm);
        END;
        CREATE TABLE translation_cache (
            source_hash TEXT PRIMARY KEY,
            source_text TEXT NOT NULL,
            translated_text TEXT NOT NULL,
            provider TEXT NOT NULL,
            created_at INTEGER NOT NULL
        );
        CREATE TABLE db_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
        """
    )
    return conn


def normalize_name_key(name: str) -> str:
    s = name.lower().replace("é", "e")
    s = re.sub(r"[^a-z0-9]+", " ", s)
    return re.sub(r"\s+", " ", s).strip()


def normalize_local_id(local_id: str) -> str:
    s = local_id.strip().upper()
    return str(int(s)) if s.isdigit() else s


def build_database(en_sets: List[str], tw_sets: List[str], cn_sets: List[str], glossary_path: Path, out_db: Path) -> None:
    t0 = time.time()
    norm = ZhNormalizer(glossary_path)
    db_version = datetime.datetime.utcnow().strftime("%Y%m%d")

    print("1/4 并发拉取繁中 + 简中卡牌...")
    cn_cards = fetch_cards_for_sets("zh-cn", cn_sets, max_workers=32)
    tw_cards = fetch_cards_for_sets("zh-tw", tw_sets, max_workers=32)
    all_zh_cards = cn_cards + tw_cards

    strict_map: Dict[Tuple[Any, ...], Dict[str, Any]] = {}
    relaxed_map: Dict[Tuple[Any, ...], Dict[str, Any]] = {}
    for c in all_zh_cards:
        sfp = make_strict_fingerprint(c)
        if sfp and sfp not in strict_map:
            strict_map[sfp] = c
        rfp = make_relaxed_fingerprint(c)
        if rfp and rfp not in relaxed_map:
            relaxed_map[rfp] = c

    print("2/4 并发拉取英文现代系列卡牌...")
    en_cards = fetch_cards_for_sets("en", en_sets, max_workers=32)

    print("3/4 跨语种对齐、繁转简校准并写入 SQLite...")
    conn = init_sqlite_db(out_db)
    now_ts = int(time.time())
    matched = 0
    rows = []

    for c in en_cards:
        card_id = c.get("id") or ""
        set_obj = c.get("set") or {}
        set_id = set_obj.get("id") or card_id.split("-")[0]
        ptcgl_code = PTCGL_SET_CODE_MAP.get(set_id, set_id.upper())
        local_id = str(c.get("localId") or "")
        local_id_norm = normalize_local_id(local_id)
        name_en = c.get("name") or ""
        name_en_norm = normalize_name_key(name_en)

        zh_card = None
        zh_source = "unmatched"
        name_zh = abilities_zh = attacks_zh = effect_zh = None

        sfp = make_strict_fingerprint(c)
        if sfp and sfp in strict_map:
            zh_card = strict_map[sfp]
            zh_source = "tcgdex_strict"
            matched += 1
        else:
            rfp = make_relaxed_fingerprint(c)
            if rfp and rfp in relaxed_map:
                zh_card = relaxed_map[rfp]
                zh_source = "tcgdex_relaxed"
                matched += 1

        if zh_card is not None:
            name_zh = norm.normalize(zh_card.get("name"))
            abilities_zh = format_abilities(zh_card.get("abilities"), norm)
            attacks_zh = format_attacks(zh_card.get("attacks"), norm)
            effect_zh = norm.normalize(zh_card.get("effect"))
        elif name_en_norm in STAPLE_TRAINER_ENERGY_ZH:
            name_zh, effect_zh = STAPLE_TRAINER_ENERGY_ZH[name_en_norm]
            zh_source = "staple_dict"
            matched += 1

        rows.append((
            card_id, set_id, ptcgl_code, local_id, local_id_norm,
            name_en, name_en_norm, name_zh, c.get("category") or "",
            c.get("hp"), ",".join(c.get("types") or []), c.get("regulationMark") or "",
            format_abilities(c.get("abilities"), None),
            format_attacks(c.get("attacks"), None),
            c.get("effect") or "",
            abilities_zh, attacks_zh, effect_zh, zh_source, now_ts,
        ))

    conn.executemany(
        """
        INSERT OR REPLACE INTO cards (
            card_id, set_id, ptcgl_code, local_id, local_id_norm,
            name_en, name_en_norm, name_zh, category, hp, types, regulation_mark,
            abilities_en, attacks_en, effect_en,
            abilities_zh, attacks_zh, effect_zh, zh_source, updated_at
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        rows,
    )
    conn.executemany(
        "INSERT INTO db_meta(key, value) VALUES (?, ?)",
        [
            ("schema_version", "1"),
            ("db_version", db_version),
            ("built_at", str(now_ts)),
            ("total_cards", str(len(rows))),
            ("matched_zh_cards", str(matched)),
        ],
    )
    conn.commit()
    conn.execute("VACUUM")
    conn.close()
    print(f"4/4 完成！版本 v{db_version}，英文 {len(rows)} 张，简中对齐 {matched} 张，耗时 {time.time() - t0:.1f}s")


def main() -> None:
    parser = argparse.ArgumentParser(description="自动发现并构建 PTCG Live 最新中英卡库")
    parser.add_argument("--dry-run-sets", action="store_true", help="仅打印自动发现的系列列表，不下载")
    parser.add_argument("--glossary", default=str(Path(__file__).parent / "ptcg_glossary.json"))
    parser.add_argument("--out", default=str(Path(__file__).parent / "output" / "ptcg_cards.db"))
    args = parser.parse_args()

    en_sets, tw_sets, cn_sets = discover_modern_sets()
    print(f"自动发现系列：en={len(en_sets)}, zh-tw={len(tw_sets)}, zh-cn={len(cn_sets)}")
    if args.dry_run_sets:
        print("EN:", en_sets)
        print("TW:", tw_sets)
        print("CN:", cn_sets)
        return

    build_database(en_sets, tw_sets, cn_sets, Path(args.glossary), Path(args.out))


if __name__ == "__main__":
    main()
