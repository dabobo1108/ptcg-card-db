#!/usr/bin/env python3
"""
Pokémon TCG Live 中英卡牌数据库全自动构建管线 v4.0 (build_card_db.py)

本版核心升级（基于 Android 14 真模拟器 120 张实机卡面质检修复全部根因）：
1. 彻底消除训练家卡指纹碰撞（绝不再出现 Rare Candy -> 好伤药、Dragon Elixir -> 根状化石等错配）：
   - 优先查高频官中训练家/特殊能量词典；
   - 训练家指纹仅在「英文唯一且中文唯一（1-to-1）」时才允许匹配。
2. 接入 PokéAPI 官方全 1,025 只简体中文宝可梦图鉴名（zh-Hans），彻底杜绝 Charcadet -> 秋明 污染
   与 Piplup / Meloetta / Flygon / Lilligant / Mega Lopunny ex 漏匹配，完整保留训练家专属前缀（N的/莉莉艾的/奇树的/赫普的/火箭队的）与地区形态前缀。
3. 清理「重重洗牌库库」叠字并大幅扩充 PTCG 规则句式翻译引擎，进一步压缩中英混杂。
"""

from __future__ import annotations

import argparse
import concurrent.futures
import csv
import io
import json
import re
import sqlite3
import time
import urllib.error
import urllib.request
from collections import Counter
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
POKEAPI_SPECIES_CSV = (
    "https://raw.githubusercontent.com/PokeAPI/pokeapi/master/data/v2/csv/pokemon_species_names.csv"
)
DB_VERSION = "6"

PTCGL_SET_CODE_MAP: Dict[str, str] = {
    "sv01": "SVI", "sv02": "PAL", "sv03": "OBF", "sv03.5": "MEW",
    "sv04": "PAR", "sv04.5": "PAF", "sv05": "TEF", "sv06": "TWM",
    "sv06.5": "SFA", "sv07": "SCR", "sv08": "SSP", "sv08.5": "PRE",
    "sv09": "JTG", "sv10": "DRI", "sv10.5b": "BLK", "sv10.5w": "WHT",
    "svp": "SVP", "sve": "SVE",
    "me01": "MEG", "me02": "PFL", "me02.5": "ASH", "me03": "PFO",
    "me04": "CHR", "me05": "PBK", "me06": "DLR", "mep": "MEP", "mee": "MEE",
}

TRAINER_OWNER_PREFIXES: List[Tuple[str, str]] = [
    ("Team Rocket's ", "火箭队的"),
    ("N's ", "N的"),
    ("Hop's ", "赫普的"),
    ("Iono's ", "奇树的"),
    ("Lillie's ", "莉莉艾的"),
    ("Marnie's ", "玛俐的"),
    ("Steven's ", "大吾的"),
    ("Cynthia's ", "竹兰的"),
    ("Ethan's ", "阿响的"),
    ("Misty's ", "小霞的"),
    ("Arven's ", "派帕的"),
    ("Brock's ", "小刚的"),
]

REGIONAL_PREFIXES: List[Tuple[str, str]] = [
    ("Alolan ", "阿罗拉 "),
    ("Galarian ", "伽勒尔 "),
    ("Hisuian ", "洗翠 "),
    ("Paldean ", "帕底亚 "),
]

EXTRA_ATTACK_ZH: Dict[str, str] = {
    "combustion": "燃烧",
    "burning flare": "炽焰闪光",
    "corkscrew punch": "螺旋拳",
    "confront": "对峙",
    "tackle": "撞击",
    "scratch": "抓",
    "ember": "火花",
    "bite": "咬住",
    "slash": "劈开",
    "headbutt": "头锤",
    "quick attack": "电光一闪",
    "flamethrower": "喷射火焰",
    "fire spin": "火焰旋涡",
    "water gun": "水枪",
    "hydro pump": "水炮",
    "thunder shock": "电击",
    "thunderbolt": "十万伏特",
    "razor leaf": "飞叶快刀",
    "vine whip": "藤鞭",
    "solar beam": "日光束",
    "psychic": "精神强念",
    "confusion": "念力",
    "shadow ball": "暗影球",
    "rock throw": "落石",
    "earthquake": "地震",
    "low kick": "踢倒",
    "karate chop": "空手劈",
    "crunch": "咬碎",
    "dark pulse": "恶之波动",
    "iron tail": "铁尾",
    "metal claw": "金属爪",
    "dragon claw": "龙爪",
    "hyper beam": "破坏光线",
    "body slam": "泰山压顶",
    "pound": "拍击",
    "ram": "冲撞",
    "gnaw": "啃咬",
    "peck": "啄",
    "wing attack": "翅膀攻击",
    "gust": "起风",
    "slap": "拍打",
    "kick": "踢",
    "punch": "拳击",
    "smash": "猛击",
    "claw slash": "利爪劈开",
    "fury swipes": "乱抓",
    "double-edge": "舍身冲撞",
    "take down": "猛撞",
    "pluck": "啄食",
    "strafe": "扫射",
    "cosmic beam": "宇宙光线",
    "gobble down": "大口吞食",
    "full moon rondo": "满月轮舞曲",
    "illusory impulse": "幻影冲击",
    "stomping waltz": "踏步华尔兹",
    "fire wing": "火焰之翼",
}

EXTRA_ABILITY_ZH: Dict[str, str] = {
    "fairy zone": "妖精领域",
    "excited turbo": "狂热涡轮",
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
    "unfair stamp": ("不公平印章（ACE SPEC）", "这张卡只有在自己上个对手回合有宝可梦昏厥时才可使用。双方各自将手牌放回牌库并重洗，自己抽5张卡，对手抽2张卡。"),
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
    "surfer": ("冲浪者", "将自己的战斗宝可梦与备战宝可梦互换。然后，从牌库抽卡直到手牌达到5张。"),
    "clemont s quick wit": ("希特隆的机智", "将自己场上所有【雷】宝可梦各恢复60点HP。"),
    "dragon elixir": ("龙之秘药", "将自己战斗场的1只【龙】宝可梦恢复60点HP。"),
    "enriching energy": ("丰饶能量（ACE SPEC）", "附于宝可梦身上时提供1个[无]能量。从手牌将这张卡附于自己的宝可梦身上时，从自己的牌库抽出4张卡。"),
    "spiky energy": ("尖刺能量", "附于宝可梦身上时提供1个[无]能量。若附有这张卡的宝可梦在战斗场受到对手招式的伤害，在使用招式的宝可梦身上放置2个伤害指示物。"),
    "luminous energy": ("光辉能量", "附于宝可梦身上时提供1个任意属性能量。若该宝可梦身上还附有其他特殊能量，则只提供1个[无]能量。"),
    "jet energy": ("喷射能量", "附于宝可梦身上时提供1个[无]能量。从手牌将这张卡附于备战宝可梦身上时，将该宝可梦与战斗宝可梦互换。"),
    "mist energy": ("薄雾能量", "附于宝可梦身上时提供1个[无]能量。附有这张卡的宝可梦不受到对手宝可梦招式的效果影响。"),
    "reversal energy": ("逆转能量", "若自己剩余奖赏卡张数比对手多，且附于非规则框进化宝可梦身上，则提供3个任意属性能量；否则提供1个[无]能量。"),
    "legacy energy": ("传承能量（ACE SPEC）", "提供1个任意属性能量。附有这张卡的宝可梦因对手招式伤害昏厥时，对手少拿1张奖赏卡（每场对战仅限1次）。"),
    "neo upper energy": ("新上级能量（ACE SPEC）", "附于2阶进化宝可梦身上时提供2个任意属性能量；否则提供1个[无]能量。"),
    "acerola s mischief": ("阿塞萝拉的恶作剧", "只有在对手剩余奖赏卡为2张以下时才可使用。在下个对手回合，自己所有宝可梦受到对手宝可梦ex的招式伤害-50点。"),
    "lillie s determination": ("莉莉艾的决心", "将自己的手牌全部放回牌库并重洗，然后抽6张卡；若自己剩余奖赏卡为6张，则改为抽8张卡。"),
    "wally s compassion": ("满充的体贴", "将自己的1只超级进化宝可梦ex恢复全部HP，然后将其身上附着的全部能量放回手牌。"),
    "lt surge s bargain": ("马志士的交易", "询问对手是否让你拿1张奖赏卡；若对手同意则拿1张奖赏卡，否则从牌库抽4张卡。"),
    "dawn": ("小光", "从自己的牌库选择基础、1阶进化、2阶进化宝可梦卡各最多1张，在给对手看过后加入手牌。并且重洗牌库。"),
    "jumbo ice cream": ("巨无霸冰淇淋", "若自己的战斗宝可梦身上附有3个以上能量，则将其恢复80点HP。"),
    "battle cage": ("对战铁笼", "只要这张竞技场卡在场上，双方备战宝可梦均不会因对手宝可梦的招式或特性被放置伤害指示物。"),
    "sacred charm": ("神圣护符", "附有这张卡的宝可梦受到对手拥有特性的宝可梦的招式伤害-30点。"),
    "call bell": ("帮忙铃", "这张卡只有在后攻玩家自己的第1个回合才可使用。从自己的牌库选择1张支持者卡，在给对手看过后加入手牌。并且重洗牌库。"),
    "jasmine s gaze": ("阿蜜的目光", "在下个对手的回合，自己所有宝可梦受到对手宝可梦招式的伤害-30点（计算弱点与抵抗力后）。"),
    "passho berry": ("福禄果", "附有这张卡的宝可梦受到对手【水】宝可梦招式的伤害时，该伤害-60点，并将这张卡丢弃。"),
    "brock s scouting": ("小刚的发掘", "从自己的牌库选择最多2张基础宝可梦卡或1张进化宝可梦卡，在给对手看过后加入手牌。并且重洗牌库。"),
    "n s pp up": ("N的PP提升剂", "从自己的弃牌区选择1张基本能量卡，附于自己备战区的1只「N的宝可梦」身上。"),
    "basic grass energy": ("基本草能量", "提供1个[草]能量。"),
    "basic fire energy": ("基本火能量", "提供1个[火]能量。"),
    "basic water energy": ("基本水能量", "提供1个[水]能量。"),
    "basic lightning energy": ("基本雷能量", "提供1个[雷]能量。"),
    "basic psychic energy": ("基本超能量", "提供1个[超]能量。"),
    "basic fighting energy": ("基本斗能量", "提供1个[斗]能量。"),
    "basic darkness energy": ("基本恶能量", "提供1个[恶]能量。"),
    "basic metal energy": ("基本钢能量", "提供1个[钢]能量。"),
}

PTCG_EFFECT_RULES: List[Tuple[re.Pattern[str], str]] = [
    (re.compile(r"(?i)This Pok[eé]mon also does (\d+) damage to itself\.?"), r"这只宝可梦也受到\1点伤害。"),
    (re.compile(r"(?i)During your next turn, this Pok[eé]mon can't attack\.?"), "在下个自己的回合，这只宝可梦无法使用招式。"),
    (re.compile(r"(?i)During your next turn, this Pok[eé]mon can't use ([^.]+)\.?"), r"在下个自己的回合，这只宝可梦无法使用「\1」。"),
    (re.compile(r"(?i)Discard (\d+|an|a) Energy from this Pok[eé]mon\.?"), r"将这只宝可梦身上附着的\1个能量丢弃。"),
    (re.compile(r"(?i)Discard all Energy from this Pok[eé]mon\.?"), "将这只宝可梦身上附着的全部能量丢弃。"),
    (re.compile(r"(?i)Before doing damage, discard all Pok[eé]mon Tools from your opponent's Active Pok[eé]mon\.?"), "在造成伤害前，将对手战斗宝可梦身上附着的全部宝可梦道具丢弃。"),
    (re.compile(r"(?i)You may switch this Pok[eé]mon with 1 of your Benched Pok[eé]mon\.?"), "可将这只宝可梦与自己的1只备战宝可梦互换。"),
    (re.compile(r"(?i)Switch this Pok[eé]mon with 1 of your Benched Pok[eé]mon\.?"), "将这只宝可梦与自己的1只备战宝可梦互换。"),
    (re.compile(r"(?i)Switch out your opponent's Active Pok[eé]mon to the Bench\.?"), "将对手的战斗宝可梦与备战宝可梦互换。"),
    (re.compile(r"(?i)If you don't have ([^.]+) on your Bench, this attack does nothing\.?"), r"若自己的备战区没有「\1」，则这个招式失败。"),
    (re.compile(r"(?i)This attack does (\d+) damage for each Prize card you have taken\.?"), r"造成自己已拿取的奖赏卡张数×\1点伤害。"),
    (re.compile(r"(?i)This attack does (\d+) damage for each Prize card your opponent has taken\.?"), r"造成对手已拿取的奖赏卡张数×\1点伤害。"),
    (re.compile(r"(?i)This attack does (\d+) more damage for each Benched Pok[eé]mon \(both yours and your opponent's\)\.?"), r"增加双方备战宝可梦总数×\1点伤害。"),
    (re.compile(r"(?i)This attack does (\d+) more damage for each of your opponent's Benched Pok[eé]mon\.?"), r"增加对手备战宝可梦数量×\1点伤害。"),
    (re.compile(r"(?i)This attack does (\d+) more damage for each of your Benched Pok[eé]mon\.?"), r"增加自己备战宝可梦数量×\1点伤害。"),
    (re.compile(r"(?i)This attack does (\d+) damage for each Energy attached to this Pok[eé]mon\.?"), r"造成这只宝可梦身上附着的能量数量×\1点伤害。"),
    (re.compile(r"(?i)This attack does (\d+) damage for each damage counter on this Pok[eé]mon\.?"), r"造成这只宝可梦身上伤害指示物数量×\1点伤害。"),
    (re.compile(r"(?i)The Weakness of each of your opponent's (?:\{N\}|Dragon) Pok[eé]mon in play is now (?:\{P\}|Psychic)\.?\s*(?:\(Apply Weakness as ×2\.\))?"), "对手场上所有【龙】宝可梦的弱点变为【超】（弱点按×2计算）。"),
    (re.compile(r"(?i)As often as you like during your turn, if you have any \{R\} Mega Evolution Pok[eé]mon ex in play, you may use this Ability\. Attach a Basic \{R\} Energy card from your hand to 1 of your Benched \{R\} Pok[eé]mon\.?"), "在自己的回合时可任意使用：若自己场上有【火】超级进化宝可梦ex，则可从手牌将1张基本【火】能量卡附于自己备战区的1只【火】宝可梦身上。"),
    (re.compile(r"「Lunatone」"), "「月石」"),
    (re.compile(r"(?i)Draw (\d+) cards?\.?"), r"从自己的牌库抽\1张卡。"),
    (re.compile(r"(?i)Draw a card\.?"), "从自己的牌库抽1张卡。"),
    (re.compile(r"(?i)Heal (\d+) damage from this Pok[eé]mon\.?"), r"将这只宝可梦恢复\1点HP。"),
    (re.compile(r"(?i)Flip a coin\. If heads, this attack does (\d+) more damage\.?"), r"掷1次硬币，若为正面，则增加\1点伤害。"),
    (re.compile(r"(?i)Flip a coin\. If tails, this attack does nothing\.?"), "掷1次硬币，若为反面，则这个招式失败。"),
    (re.compile(r"(?i)Flip (\d+) coins\. This attack does (\d+) damage for each heads\.?"), r"掷\1次硬币，造成正面出现次数×\2点伤害。"),
    (re.compile(r"(?i)Your opponent's Active Pok[eé]mon is now Poisoned\.?"), "将对手的战斗宝可梦变为中毒。"),
    (re.compile(r"(?i)Your opponent's Active Pok[eé]mon is now Burned\.?"), "将对手的战斗宝可梦变为灼伤。"),
    (re.compile(r"(?i)Your opponent's Active Pok[eé]mon is now Asleep\.?"), "将对手的战斗宝可梦变为睡眠。"),
    (re.compile(r"(?i)Your opponent's Active Pok[eé]mon is now Paralyzed\.?"), "将对手的战斗宝可梦变为麻痹。"),
    (re.compile(r"(?i)Your opponent's Active Pok[eé]mon is now Confused\.?"), "将对手的战斗宝可梦变为混乱。"),
    (re.compile(r"(?i)This attack does (\d+) damage to 1 of your opponent's Benched Pok[eé]mon\.?"), r"对对手的1只备战宝可梦造成\1点伤害。"),
    (re.compile(r"(?i)\(Don't apply Weakness and Resistance for Benched Pok[eé]mon\.\)"), "（备战宝可梦不计算弱点与抵抗力。）"),
    (re.compile(r"(?i)This attack's damage isn't affected by Resistance\.?"), "这个招式的伤害不计算抵抗力。"),
    (re.compile(r"(?i)This attack's damage isn't affected by Weakness or Resistance\.?"), "这个招式的伤害不计算弱点与抵抗力。"),
    (re.compile(r"(?i)During your opponent's next turn, this Pok[eé]mon takes (\d+) less damage from attacks[^.]*\.?"), r"在下个对手的回合，这只宝可梦受到招式的伤害-\1点。"),
    (re.compile(r"(?i)Once during your turn, you may "), "在自己的回合时可使用1次："),
    (re.compile(r"(?i)Then, shuffle your deck\.?"), "并且重洗牌库。"),
    (re.compile(r"(?i)Shuffle your deck\.?"), "重洗牌库。"),
]

FULL_SV_EN_SETS = [
    "sv01", "sv02", "sv03", "sv03.5", "sv04", "sv04.5",
    "sv05", "sv06", "sv06.5", "sv07", "sv08", "sv08.5",
    "sv09", "sv10", "sv10.5b", "sv10.5w", "svp", "sve",
    "me01", "me02", "me02.5", "me03", "me04", "me05", "me06",
]

FULL_SV_TW_SETS = [
    "SV1S", "SV1V", "SV1a", "SV2P", "SV2D", "SV2a",
    "SV3", "SV3a", "SV4K", "SV4M", "SV4a", "SV5K",
    "SV5M", "SV5a", "SV6", "SV6a", "SV7", "SV7a",
    "SV8", "SV8a", "SV9", "SV9a", "SV10", "SVD",
    "SV-P", "SVF", "SVB", "SVHM", "SVHK", "S12", "S12a",
]

FULL_SV_CN_SETS = ["SV7", "SV7a", "SV8", "SV8a", "SV9", "SV9a", "SV10"]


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


def fetch_pokeapi_zh_hans_species() -> Dict[int, str]:
    """拉取 PokéAPI 官方 1,025 只宝可梦简体中文图鉴名（zh-Hans，language_id=12）。"""
    try:
        req = urllib.request.Request(POKEAPI_SPECIES_CSV, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=20) as resp:
            text = resp.read().decode("utf-8")
        mapping: Dict[int, str] = {}
        for row in csv.DictReader(io.StringIO(text)):
            if row.get("local_language_id") == "12":
                mapping[int(row["pokemon_species_id"])] = row["name"].strip()
        return mapping
    except Exception as e:
        print(f"WARN: Failed to fetch PokéAPI zh-Hans CSV: {e}")
        return {}


class ZhNormalizer:
    def __init__(self, glossary_path: Path) -> None:
        self.cc = OpenCC("tw2sp") if OpenCC is not None else None
        self.corrections: Dict[str, str] = {}
        self.energy_symbols: Dict[str, str] = {}
        if glossary_path.exists():
            data = json.loads(glossary_path.read_text(encoding="utf-8"))
            self.corrections = dict(data.get("tw_to_cn_corrections", {}))
            self.corrections.pop("洗牌", None)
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
        out = out.replace("重重洗牌库库", "重洗牌库").replace("重重洗", "重洗")
        return out.strip()


def translate_ptcg_effect_en_to_cn(text: Optional[str]) -> str:
    if not text:
        return ""
    out = text.strip()
    for pat, repl in PTCG_EFFECT_RULES:
        out = pat.sub(repl, out)
    out = out.replace("an个", "1个").replace("a个", "1个")
    return out


def has_untranslated_english(text: Optional[str]) -> bool:
    if not text:
        return False
    cleaned = re.sub(r"\b(ex|EX|HP|VSTAR|VMAX|GX|ACE|SPEC|V)\b", "", text)
    return bool(re.search(r"[A-Za-z]{4,}", cleaned))


def normalize_attack_damages(attacks: Optional[List[Dict[str, Any]]]) -> Tuple[str, ...]:
    if not attacks:
        return ()
    return tuple(str(a.get("damage", "") or "").strip() for a in attacks)


def make_pokemon_strict_fingerprint(card: Dict[str, Any]) -> Optional[Tuple[Any, ...]]:
    if (card.get("category") or "").lower() != "pokemon":
        return None
    dex = tuple(card.get("dexId") or [])
    if not dex:
        return None
    return (
        "pokemon", dex, card.get("hp") or 0,
        tuple(sorted(card.get("types") or [])),
        normalize_attack_damages(card.get("attacks")),
        (card.get("illustrator") or "").strip().lower(),
    )


def make_pokemon_relaxed_fingerprint(card: Dict[str, Any]) -> Optional[Tuple[Any, ...]]:
    if (card.get("category") or "").lower() != "pokemon":
        return None
    dex = tuple(card.get("dexId") or [])
    if not dex:
        return None
    return (
        "pokemon", dex, card.get("hp") or 0,
        tuple(sorted(card.get("types") or [])),
        normalize_attack_damages(card.get("attacks")),
    )


def make_trainer_fingerprint(card: Dict[str, Any]) -> Optional[Tuple[Any, ...]]:
    if (card.get("category") or "").lower() != "trainer":
        return None
    illustrator = (card.get("illustrator") or "").strip().lower()
    reg = (card.get("regulationMark") or "").strip().upper()
    trainer_type = (card.get("trainerType") or "").strip().lower()
    if not illustrator or not reg or not trainer_type:
        return None
    return ("trainer", trainer_type, reg, illustrator)


def translate_cost_cn(cost_list: Optional[List[str]]) -> str:
    cost = "/".join(cost_list or [])
    return (
        cost.replace("Grass", "草").replace("Fire", "火").replace("Water", "水")
        .replace("Lightning", "雷").replace("Psychic", "超").replace("Fighting", "斗")
        .replace("Darkness", "恶").replace("Metal", "钢").replace("Dragon", "龙")
        .replace("Colorless", "无")
    )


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


def format_abilities_rule_cn(
    abilities: Optional[List[Dict[str, Any]]],
    ability_dict: Dict[str, str],
) -> str:
    if not abilities:
        return ""
    lines = []
    for ab in abilities:
        raw_name = (ab.get("name") or "").strip()
        zh_name = ability_dict.get(raw_name.lower(), raw_name)
        effect = translate_ptcg_effect_en_to_cn(ab.get("effect"))
        lines.append(f"【特性】{zh_name}：{effect}")
    return "\n".join(lines)


def format_attacks(attacks: Optional[List[Dict[str, Any]]], norm: Optional[ZhNormalizer] = None) -> str:
    if not attacks:
        return ""
    lines = []
    for atk in attacks:
        cost = translate_cost_cn(atk.get("cost")) if norm else "/".join(atk.get("cost") or [])
        name = atk.get("name") or ""
        dmg = str(atk.get("damage") or "")
        effect = atk.get("effect") or ""
        if norm:
            name = norm.normalize(name) or ""
            effect = norm.normalize(effect) or ""
        header = f"[{cost}] {name}" + (f" ({dmg})" if dmg else "")
        lines.append(f"{header}\n{effect}" if effect else header)
    return "\n\n".join(lines)


def format_attacks_rule_cn(
    attacks: Optional[List[Dict[str, Any]]],
    attack_dict: Dict[str, str],
) -> str:
    if not attacks:
        return ""
    lines = []
    for atk in attacks:
        cost = translate_cost_cn(atk.get("cost"))
        raw_name = (atk.get("name") or "").strip()
        zh_name = attack_dict.get(raw_name.lower(), raw_name)
        dmg = str(atk.get("damage") or "")
        effect = translate_ptcg_effect_en_to_cn(atk.get("effect"))
        header = f"[{cost}] {zh_name}" + (f" ({dmg})" if dmg else "")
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


def compose_pokemon_zh_name(name_en: str, base_species_zh: str) -> str:
    """结合训练家前缀、地区形态、超级进化与 ex/VSTAR 后缀合成精准官中卡名。"""
    prefix_parts: List[str] = []
    rest = name_en.strip()

    for en_p, zh_p in TRAINER_OWNER_PREFIXES:
        if rest.startswith(en_p):
            prefix_parts.append(zh_p)
            rest = rest[len(en_p):]
            break

    if rest.startswith("Mega "):
        prefix_parts.append("超级")
        rest = rest[len("Mega "):]

    for en_r, zh_r in REGIONAL_PREFIXES:
        if rest.startswith(en_r):
            prefix_parts.append(zh_r)
            rest = rest[len(en_r):]
            break

    suffix = ""
    low = name_en.lower().strip()
    if low.endswith(" ex"):
        suffix = "ex"
    elif low.endswith(" vstar"):
        suffix = "VSTAR"
    elif low.endswith(" vmax"):
        suffix = "VMAX"

    return f"{''.join(prefix_parts)}{base_species_zh}{suffix}"


def build_database(en_sets: List[str], tw_sets: List[str], cn_sets: List[str], glossary_path: Path, out_db: Path) -> None:
    t0 = time.time()
    norm = ZhNormalizer(glossary_path)

    print("1/5 拉取 PokéAPI 全 1,025 只官方简体中文宝可梦图鉴名...")
    dex_to_zh_name = fetch_pokeapi_zh_hans_species()
    print(f"  官方简中图鉴已加载 {len(dex_to_zh_name)} 只")

    print("2/5 并发拉取繁中 + 简中卡牌...")
    cn_cards = fetch_cards_for_sets("zh-cn", cn_sets, max_workers=32)
    tw_cards = fetch_cards_for_sets("zh-tw", tw_sets, max_workers=32)
    all_zh_cards = cn_cards + tw_cards

    strict_poke_map: Dict[Tuple[Any, ...], Dict[str, Any]] = {}
    relaxed_poke_map: Dict[Tuple[Any, ...], Dict[str, Any]] = {}
    zh_trainer_groups: Dict[Tuple[Any, ...], List[Dict[str, Any]]] = {}

    for c in all_zh_cards:
        sfp = make_pokemon_strict_fingerprint(c)
        if sfp and sfp not in strict_poke_map:
            strict_poke_map[sfp] = c
        rfp = make_pokemon_relaxed_fingerprint(c)
        if rfp and rfp not in relaxed_poke_map:
            relaxed_poke_map[rfp] = c
        tfp = make_trainer_fingerprint(c)
        if tfp:
            zh_trainer_groups.setdefault(tfp, []).append(c)

    # 仅保留在中文库中唯一对应单一卡名的训练家指纹，彻底杜绝撞车
    unique_zh_trainer_map: Dict[Tuple[Any, ...], Dict[str, Any]] = {}
    for tfp, cards in zh_trainer_groups.items():
        distinct_names = {norm.normalize(x.get("name")) or "" for x in cards}
        if len(distinct_names) == 1:
            unique_zh_trainer_map[tfp] = cards[0]

    print("3/5 并发拉取英文全量现代系列卡牌...")
    en_cards = fetch_cards_for_sets("en", en_sets, max_workers=32)

    # 统计英文训练家指纹对应多少个不同卡名：只有 1 个不同卡名时才允许 1-to-1 对齐
    en_trainer_names_by_fp: Dict[Tuple[Any, ...], set] = {}
    for c in en_cards:
        tfp = make_trainer_fingerprint(c)
        if tfp:
            en_trainer_names_by_fp.setdefault(tfp, set()).add(normalize_name_key(c.get("name") or ""))

    # 从严格对齐的官方宝可梦卡中自动挖掘 EN->ZH 招式名与特性名词典
    attack_en_to_zh: Dict[str, str] = dict(EXTRA_ATTACK_ZH)
    ability_en_to_zh: Dict[str, str] = dict(EXTRA_ABILITY_ZH)
    for c in en_cards:
        sfp = make_pokemon_strict_fingerprint(c)
        zh_c = strict_poke_map.get(sfp) if sfp else None
        if not zh_c:
            continue
        en_atks = c.get("attacks") or []
        zh_atks = zh_c.get("attacks") or []
        if len(en_atks) == len(zh_atks):
            for ea, za in zip(en_atks, zh_atks):
                en_n = (ea.get("name") or "").strip().lower()
                zh_n = norm.normalize(za.get("name")) or ""
                if en_n and zh_n and en_n not in attack_en_to_zh:
                    attack_en_to_zh[en_n] = zh_n
        en_abs = c.get("abilities") or []
        zh_abs = zh_c.get("abilities") or []
        if len(en_abs) == len(zh_abs):
            for ea, za in zip(en_abs, zh_abs):
                en_n = (ea.get("name") or "").strip().lower()
                zh_n = norm.normalize(za.get("name")) or ""
                if en_n and zh_n and en_n not in ability_en_to_zh:
                    ability_en_to_zh[en_n] = zh_n

    print(f"  挖掘官方中英招式名 {len(attack_en_to_zh)} 条，特性名 {len(ability_en_to_zh)} 条")
    print("4/5 跨语种严格对齐 + 全 1025 图鉴补齐 + 规则句式翻译...")

    conn = init_sqlite_db(out_db)
    now_ts = int(time.time())
    cnt_official = 0
    cnt_pure_rule = 0
    cnt_partial_rule = 0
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
        category = (c.get("category") or "").lower()

        zh_card = None
        zh_source = "unmatched"
        name_zh: Optional[str] = None
        abilities_zh: Optional[str] = None
        attacks_zh: Optional[str] = None
        effect_zh: Optional[str] = None

        # 优先级 1：高频官方训练家/特殊能量精确词典（杜绝任何误配）
        if name_en_norm in STAPLE_TRAINER_ENERGY_ZH:
            name_zh, effect_zh = STAPLE_TRAINER_ENERGY_ZH[name_en_norm]
            zh_source = "staple_dict"
            cnt_official += 1
        elif category == "pokemon":
            sfp = make_pokemon_strict_fingerprint(c)
            if sfp and sfp in strict_poke_map:
                zh_card = strict_poke_map[sfp]
                zh_source = "tcgdex_strict"
            else:
                rfp = make_pokemon_relaxed_fingerprint(c)
                if rfp and rfp in relaxed_poke_map:
                    zh_card = relaxed_poke_map[rfp]
                    zh_source = "tcgdex_relaxed"

            if zh_card is not None:
                name_zh = norm.normalize(zh_card.get("name"))
                abilities_zh = format_abilities(zh_card.get("abilities"), norm)
                attacks_zh = format_attacks(zh_card.get("attacks"), norm)
                effect_zh = norm.normalize(zh_card.get("effect"))
                cnt_official += 1
            else:
                dex_list = c.get("dexId") or []
                if len(dex_list) >= 1 and int(dex_list[0]) in dex_to_zh_name:
                    base_zh = dex_to_zh_name[int(dex_list[0])]
                    name_zh = compose_pokemon_zh_name(name_en, base_zh)
                    abilities_zh = format_abilities_rule_cn(c.get("abilities"), ability_en_to_zh)
                    attacks_zh = format_attacks_rule_cn(c.get("attacks"), attack_en_to_zh)
                    effect_zh = translate_ptcg_effect_en_to_cn(c.get("effect"))
                    combined_check = f"{abilities_zh or ''} {attacks_zh or ''} {effect_zh or ''}"
                    if has_untranslated_english(combined_check):
                        zh_source = "dex_rule_partial"
                        cnt_partial_rule += 1
                    else:
                        zh_source = "dex_rule_complete"
                        cnt_pure_rule += 1
        elif category == "trainer":
            tfp = make_trainer_fingerprint(c)
            # 严格 1-to-1 唯一性校验：英文仅 1 张卡名且中文仅 1 张卡名时才匹配
            if (
                tfp
                and tfp in unique_zh_trainer_map
                and len(en_trainer_names_by_fp.get(tfp, set())) == 1
            ):
                zh_card = unique_zh_trainer_map[tfp]
                name_zh = norm.normalize(zh_card.get("name"))
                effect_zh = norm.normalize(zh_card.get("effect"))
                zh_source = "tcgdex_trainer_unique"
                cnt_official += 1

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
    total_zh = cnt_official + cnt_pure_rule + cnt_partial_rule
    conn.executemany(
        "INSERT INTO db_meta(key, value) VALUES (?, ?)",
        [
            ("schema_version", "1"),
            ("db_version", DB_VERSION),
            ("built_at", str(now_ts)),
            ("total_cards", str(len(rows))),
            ("matched_zh_cards", str(total_zh)),
        ],
    )
    conn.commit()
    conn.execute("VACUUM")
    conn.close()
    print(
        f"5/5 完成！总计 {len(rows)} 张卡，纯中文直出 {cnt_official + cnt_pure_rule} 张 "
        f"(官中 {cnt_official} + 招式/规则纯中 {cnt_pure_rule})，需端侧补全 {cnt_partial_rule} 张，耗时 {time.time() - t0:.1f}s"
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--glossary", default=str(Path(__file__).parent / "ptcg_glossary.json"))
    parser.add_argument("--out", default=str(Path(__file__).parent / "output" / "ptcg_cards.db"))
    args = parser.parse_args()
    build_database(FULL_SV_EN_SETS, FULL_SV_TW_SETS, FULL_SV_CN_SETS, Path(args.glossary), Path(args.out))


if __name__ == "__main__":
    main()
