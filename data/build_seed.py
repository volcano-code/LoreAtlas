"""Rebuild the audited M5 bibliographic seed. No novel text or cover assets."""
import json
from pathlib import Path

CHECKED = "2026-10-20"
M5_CHECKED = "2026-10-22"
SOURCES = []
ENTITIES = []
WORKS = []


def source(key, title, url, kind="publisher", notes="已核对页面中的书目事实；不包含页面正文或封面授权。", checked_at=CHECKED):
    SOURCES.append({"id": key, "title": title, "url": url, "sourceType": kind,
                    "checkedAt": checked_at, "permissions": {"metadata": True, "embedding": False,
                    "llmContext": False, "fullText": False}, "notes": notes})
    return key


def entity(key, name, english, kind, categories, aliases=()):
    ENTITIES.append({"id": key, "name": name, "englishName": english, "type": kind,
                     "categories": categories, "aliases": list(aliases)})
    return key


def relation(key, evidence, role="protagonist"):
    return {"entityId": key, "role": role, "evidenceIds": [evidence], "reviewStatus": "source_checked"}


def edition(key, language, title, source_id, isbn=None, translator=None, publisher="Games Workshop"):
    origin = next(s for s in SOURCES if s["id"] == source_id)
    return {"id": key, "language": language, "title": title, "publisher": publisher,
            "translator": translator, "isbn": isbn, "verification": "verified",
            "sourceIds": [source_id], "access": "external", "url": origin["url"]}


def work(key, title, zh, category, author, series, source_ids, intro, relations=(), editions=(), sequence=None, official=False, aliases=()):
    WORKS.append({"id": key, "title": title, "chineseTitle": zh,
                  "chineseTitleStatus": "official" if official else ("working" if zh else "none"),
                  "category": category, "author": author, "series": series, "sequence": sequence,
                  "kind": "novel", "year": None, "intro": intro, "introStatus": "bibliographic",
                  "aliases": list(aliases), "verifiedChinese": any(e["language"] == "zh-CN" and e["verification"] == "verified" for e in editions),
                  "siteReadable": False, "sourceIds": source_ids, "entities": list(relations), "editions": list(editions)})


gf1 = source("ss-gotrek-first", "Gotrek and Felix: The First Omnibus — 出版方书目", "https://www.simonandschuster.com/books/Gotrek-and-Felix-The-First-Omnibus/William-King/Warhammer-Chronicles/9781784967857", notes="核对作者、人物及合集列出的 Trollslayer、Skavenslayer、Daemonslayer 顺序。目录仅收录后两部长篇；不将此顺序写成官方剧情时间线，不把合集 ISBN 用于单篇。", checked_at=M5_CHECKED)
hr = source("ss-horus-rising", "Horus Rising — 出版方书目", "https://www.simonandschuster.com/books/Horus-Rising/Dan-Abnett/The-Horus-Heresy-Saga/9781836093145", notes="标题区标为 The Horus Heresy 第 1 部，作者介绍亦称原系列开篇；本页版本同时属于 12 部精选 Saga，不能将其全部编号套用原系列。核对 ISBN 9781836093145。", checked_at=M5_CHECKED)
hrzh = source("douban-horus-rising-zh", "战锤·荷鲁斯之乱：荷鲁斯崛起 — 豆瓣阅读正式出版信息", "https://read.douban.com/ebook/314020996/", "authorized_retailer", "页面列明赵笛译、浙江科学技术出版社、2020-05、ISBN 9787534188541、提供方浙版数媒；购买不等于本站传播许可。")
fg = source("ss-false-gods", "Horus Heresy - False Gods — 出版方书目", "https://www.simonandschuster.com/books/Horus-Heresy-False-Gods/Graham-McNeill/The-Horus-Heresy/9781849707466", notes="标题区明确标为 The Horus Heresy 第 2 部；核对作者 Graham McNeill 与 ISBN 9781849707466。编号为出版系列顺序，不是故事年代。", checked_at=M5_CHECKED)
sw = source("ss-soul-wars", "Soul Wars — 出版方书目", "https://www.simonandschuster.com/books/Soul-Wars/Josh-Reynolds/Warhammer-Age-of-Sigmar/9781784969899")
ec = source("ss-elemental-council", "Elemental Council — 出版方书目", "https://www.simonandschuster.com/books/Elemental-Council/Noah-Van-Nguyen/Warhammer-40-000/9781836091899")
gf4 = source("ss-gotrek-fourth", "Gotrek and Felix: The Fourth Omnibus — 出版方书目", "https://www.simonandschuster.com/books/Gotrek-and-Felix-The-Fourth-Omnibus/Nathan-Long/Warhammer-Chronicles/9781781939598")
gf6 = source("ss-gotrek-sixth", "Gotrek and Felix: The Sixth Omnibus — 出版方书目", "https://www.simonandschuster.com/books/Gotrek-and-Felix-The-Sixth-Omnibus/David-Guymer/Warhammer-Chronicles/9781800260047")
jr = source("ss-josh-reynolds", "Josh Reynolds — 出版方作者书目", "https://www.simonandschuster.com/authors/Josh-Reynolds/503002159", notes="页面列明所录 AOS 作品的作者、名称及部分系列归属；未据此推断角色视角、剧情、初版年份或单行本 ISBN。")
gm = source("ss-gotrek-maleneth", "Gotrek and Maleneth: The Omnibus — 出版方书目", "https://www.simonandschuster.com/books/Gotrek-and-Maleneth-The-Omnibus/Darius-Hinks/Warhammer-Age-of-Sigmar/9781804079669", notes="页面说明合集含三部长篇、一部中篇及四篇短篇；作者介绍列出 Ghoulslayer、Gitslayer、Soulslayer。路线收录顺序另由 wc-gotrek-maleneth-contents 支持，未推断数字系列编号。", checked_at=M5_CHECKED)
gh = source("ss-ghoulslayer", "Ghoulslayer — 出版方书目", "https://www.simonandschuster.com/books/Ghoulslayer/Darius-Hinks/Warhammer-Age-of-Sigmar/9781789990553")
eis = source("ss-eisenhorn-omnibus", "Eisenhorn: The Omnibus — 出版方书目", "https://www.simonandschuster.com/books/Eisenhorn-The-Omnibus/Dan-Abnett/Warhammer-40-000/9781789990546", notes="核对 Dan Abnett、Gregor Eisenhorn 与审判庭；合集依次列出 Xenos、Malleus、Hereticus、The Magos，并含短篇。本项目核心三部路线只采用前三部的收录顺序，不声称覆盖完整合集。", checked_at=M5_CHECKED)
rav = source("ss-ravenor-omnibus", "Ravenor: The Omnibus — 出版方书目", "https://www.simonandschuster.com/books/Ravenor-The-Omnibus/Dan-Abnett/Warhammer-40-000/9781836090915", notes="核对作者、Gideon Ravenor 及审判庭；合集依次列出 Ravenor、Ravenor Returned、Ravenor Rogue，并含短篇。采用合集收录顺序，没有据此回填作品数字系列编号。", checked_at=M5_CHECKED)
xe = source("ss-xenos", "Xenos — 出版方书目", "https://www.simonandschuster.com/books/Xenos/Dan-Abnett/Eisenhorn/9781849708722", notes="正文明确为 Eisenhorn 第 1 部；核对作者 Dan Abnett 与 Games Workshop 英文版本 ISBN 9781849708722。原有数字编号保留，未将其解释为剧情年份。", checked_at=M5_CHECKED)
ma = source("ss-malleus", "Malleus — 出版方书目", "https://www.simonandschuster.com/books/Malleus/Dan-Abnett/Eisenhorn/9781849709613", notes="正文明确为 Eisenhorn 第 2 部；核对作者 Dan Abnett 与 Games Workshop 英文版本 ISBN 9781849709613。原有数字编号保留，未将其解释为剧情年份。", checked_at=M5_CHECKED)
he = source("ss-hereticus", "Hereticus — 出版方书目", "https://www.simonandschuster.com/books/Hereticus/Dan-Abnett/Eisenhorn/9781849709651")
gi = source("ss-galaxy-in-flames", "Horus Heresy - Galaxy in Flames — 出版方书目", "https://www.simonandschuster.com/books/Horus-Heresy-Galaxy-in-Flames/Ben-Counter/The-Horus-Heresy/9781849707534", notes="标题区明确标为 The Horus Heresy 第 3 部；核对作者 Ben Counter 与 ISBN 9781849707534。编号为出版系列顺序，不是故事年代。", checked_at=M5_CHECKED)
le = source("ss-legion", "Legion — 出版方书目", "https://www.simonandschuster.com/books/Legion/Dan-Abnett/The-Horus-Heresy/9781849708067")
sc = source("ss-scars", "Scars — 出版方书目", "https://www.simonandschuster.com/books/Scars/Chris-Wraight/The-Horus-Heresy/9781849707503")
ts = source("ss-a-thousand-sons", "A Thousand Sons — 出版方书目", "https://www.simonandschuster.com/books/A-Thousand-Sons/Graham-McNeill/The-Horus-Heresy/9781849708111")
fgs = source("ss-false-gods-saga", "False Gods — Saga 版出版信息与人物说明", "https://www.simonandschuster.com/books/False-Gods/Graham-McNeill/The-Horus-Heresy-Saga/9781836093947")
fgzh = source("douban-false-gods-zh", "战锤·荷鲁斯之乱：伪神 — 豆瓣阅读正式出版信息", "https://read.douban.com/ebook/314033505/?dcs=provider-63688047-%E6%B5%99%E7%89%88%E6%95%B0%E5%AA%92", "authorized_retailer", "核对标题、作者、赵笛译、浙江科学技术出版社、ISBN 9787534188565。该页简介段出现与标示作者不同的姓名，因此未采用其剧情描述或角色关系。")
gizh = source("douban-galaxy-in-flames-zh", "战锤·荷鲁斯之乱：燃烧的银河 — 豆瓣阅读正式出版信息", "https://read.douban.com/ebook/314027860/", "authorized_retailer", "核对标题、赵笛译、浙江科学技术出版社、2020-05、ISBN 9787534188558；不含站内传播许可。")
tszh = source("douban-a-thousand-sons-zh", "战锤·荷鲁斯之乱：千子 — 豆瓣阅读正式出版信息", "https://read.douban.com/ebook/334149552/", "authorized_retailer", "核对标题、赵笛译、浙江科学技术出版社、2021-07、ISBN 9787534196577；不含站内传播许可。")

# M5 sources were opened individually. Only their factual metadata is retained.
gmc = source("wc-gotrek-maleneth-contents", "Gotrek and Maleneth 合集内容 — Warhammer Community", "https://www.warhammer-community.com/en-gb/articles/ndhfp4zl/sunday-preview-get-ready-for-the-black-library-celebration/", "official", "合集内容清单按 Ghoulslayer、Gitslayer、Soulslayer 的相对顺序列出三部长篇，另有中短篇。本路线只选长篇，不声称完整角色时间线；作者拼写采用出版方页面的 Darius Hinks。", checked_at=M5_CHECKED)
dark_preview = source("wc-dark-imperium-preview", "Dark Imperium 三部曲介绍 — Warhammer Community", "https://www.warhammer-community.com/en-gb/articles/xZPhMPFN/the-warhammer-preview-online-black-library/", "official", "2020-12-05 文章的 Dark Imperium 小节确认 Guy Haley、40K 背景、基里曼、三部曲书名及 Dark Imperium / Plague War 在 Godblight 之前；未把同名作品的数字编号或初版年份写入数据。", checked_at=M5_CHECKED)
pw = source("ss-plague-war", "Plague War — 出版方书目", "https://www.simonandschuster.com/books/Plague-War/Guy-Haley/Warhammer-40-000/9781800261235", notes="明确为 Dark Imperium 第 2 部；核对 Guy Haley、基里曼、莫塔里安与死亡守卫。ISBN 9781800261235 对应 Games Workshop 英文版本；该版日期不等于作品首发年。", checked_at=M5_CHECKED)
godblight = source("ss-godblight", "Godblight — 出版方书目", "https://www.simonandschuster.com/books/Godblight/Guy-Haley/Dark-Imperium/9781800262034", notes="标题区及简介明确为 Dark Imperium 第 3 部；核对 Guy Haley、基里曼与莫塔里安，以及 Games Workshop 英文版本 ISBN 9781800262034。", checked_at=M5_CHECKED)
bequin_followup = source("wc-bequin-follow-up", "Pariah 与 Penitent 前后作关系 — Warhammer Community", "https://www.warhammer-community.com/en-gb/articles/wu7evagU/watch-dan-abnett-shed-new-light-on-eisenhorn-ravenor-and-the-long-awaited-release-of-penitent/", "official", "2021-02-19 文章确认 Dan Abnett、Penitent 是 Pariah 后续作品、Beta Bequin 视角及审判庭背景；不依据看似相同的姓名把 Beta Bequin 与其他同名人物自动合并。", checked_at=M5_CHECKED)
inquisitor_guide = source("wc-inquisitor-fiction", "审判官小说书目导览 — Warhammer Community", "https://www.warhammer-community.com/en-gb/articles/4rRrvgp3/inquisitor-fiction-infiltrate-the-archives-for-top-secret-titles-from-black-library/", "official", "2024-08-28 文章明确贝奎因系列以 Pariah 开始，支持该作品开篇编号；正文另有 Maleus 拼写，未据此修改已由出版方核实的 Malleus 标题。只保留相关书目事实，不导入剧情段落。", checked_at=M5_CHECKED)
penitent = source("ss-penitent", "Penitent — 出版方书目", "https://www.simonandschuster.com/books/Penitent/Dan-Abnett/Warhammer-40-000/9781800260382", notes="明确为 Bequin Saga 第 2 部；核对 Dan Abnett、贝奎因、Eisenhorn、Ravenor 及审判庭。Games Workshop 英文版本 ISBN 9781800260382；不作为中文译本证据。", checked_at=M5_CHECKED)
guy_haley = source("ss-guy-haley", "Guy Haley — 出版方作者书目", "https://www.simonandschuster.com/authors/Guy-Haley/501916882", notes="作者介绍明确 The Arkanaut’s Oath 与 The Ghosts of Barak-Minoz 为 Age of Sigmar 的 Drekki Flynt novels，也确认 Dark Imperium 三部曲；未列数字系列编号或单行本 ISBN 的字段保持空值。", checked_at=M5_CHECKED)
drekki_followup = source("wc-drekki-follow-up", "Drekki Flynt 前后作介绍 — Warhammer Community", "https://www.warhammer-community.com/en-gb/articles/mYgo9Ume/codewright-consults-our-kharadron-legal-expert-addresses-drekki-flynt-vs-everyone/", "official", "2024-02-08 开头确认卡拉德隆霸主角色 Drekki Flynt 在 The Arkanaut’s Oath 之后回归 The Ghosts of Barak-Minoz，作者 Guy Haley。仅采用书目与人物事实；后文虚构法律信件未作现实法律来源或复制内容。", checked_at=M5_CHECKED)
james_swallow = source("ss-james-swallow", "James Swallow — 出版方作者书目", "https://www.simonandschuster.com/authors/James-Swallow/525097988", notes="作者介绍明确 The Flight of the Eisenstein 是 James Swallow 的 Horus Heresy 长篇；与同页 Garro 中篇及合集区分，不推断 ISBN 或原系列数字编号。", checked_at=M5_CHECKED)
eisenstein_saga = source("wc-flight-eisenstein-saga", "Flight of the Eisenstein 的 Saga 版本介绍 — Warhammer Community", "https://www.warhammer-community.com/en-gb/articles/aplo2bxs/revealed-the-new-flight-of-the-eisenstein-cover-for-the-horus-heresy-saga/", "official", "2026-10-14 文章确认 James Swallow、Nathaniel Garro、死亡守卫，以及精选 The Horus Heresy Saga 第 4 部身份。此编号属于精选版本，本数据未把它自动填成原始 The Horus Heresy 全系列编号；预告不视为已核实销售库存。", checked_at=M5_CHECKED)

gotrek = entity("gotrek-gurnisson", "高崔克·葛尼森", "Gotrek Gurnisson", "character", ["fantasy", "aos"], ["高崔克", "Gotrek"])
felix = entity("felix-jaeger", "菲利克斯·耶格尔", "Felix Jaeger", "character", ["fantasy"], ["菲利克斯", "Felix"])
horus = entity("horus-lupercal", "荷鲁斯", "Horus Lupercal", "character", ["30k"], ["Horus", "卢佩卡尔"])
nagash = entity("nagash", "纳迦什", "Nagash", "character", ["aos"], ["不死之王"])
stormcast = entity("stormcast-eternals", "风暴铸造者", "Stormcast Eternals", "faction", ["aos"], ["雷铸神兵", "暴风铸造者", "Stormcast"])
tau = entity("tau-empire", "钛帝国", "T'au Empire", "faction", ["40k"], ["钛族", "Tau", "T'au"])
eisenhorn = entity("gregor-eisenhorn", "格雷戈尔·艾森霍恩", "Gregor Eisenhorn", "character", ["40k"], ["艾森霍恩", "艾森豪恩", "Eisenhorn"])
ravenor = entity("gideon-ravenor", "吉迪恩·拉文诺", "Gideon Ravenor", "character", ["40k"], ["拉文诺", "Ravenor"])
inquisition = entity("inquisition", "审判庭", "Inquisition", "faction", ["40k"], ["帝国审判庭", "Inquisitors"])
alpha = entity("alpha-legion", "阿尔法军团", "Alpha Legion", "faction", ["30k"], ["阿尔法", "Alpha"])
white = entity("white-scars", "白色伤疤", "White Scars", "faction", ["30k"], ["白疤", "白疤军团"])
khan = entity("jaghatai-khan", "察合台可汗", "Jaghatai Khan", "character", ["30k"], ["察合台", "可汗", "Khan"])
thousand = entity("thousand-sons", "千子军团", "Thousand Sons", "faction", ["30k"], ["千子"])
magnus = entity("magnus-the-red", "马格努斯", "Magnus the Red", "character", ["30k"], ["红色马格努斯", "Magnus"])
sons_horus = entity("sons-of-horus", "荷鲁斯之子", "Sons of Horus", "faction", ["30k"], ["第十六军团", "XVI Legion"])
hallowed = entity("hallowed-knights", "圣锤骑士", "Hallowed Knights", "faction", ["aos"], ["神圣骑士", "圣洁骑士"])
maleneth = entity("maleneth-witchblade", "马蕾奈斯·巫刃", "Maleneth Witchblade", "character", ["aos"], ["Maleneth", "马蕾奈斯"])
guilliman = entity("roboute-guilliman", "罗伯特·基里曼", "Roboute Guilliman", "character", ["40k"], ["基里曼", "Guilliman"])
mortarion = entity("mortarion", "莫塔里安", "Mortarion", "character", ["40k"], ["莫塔利安"])
death_guard = entity("death-guard", "死亡守卫", "Death Guard", "faction", ["30k", "40k"], ["死亡守卫军团"])
garro = entity("nathaniel-garro", "纳撒尼尔·加罗", "Nathaniel Garro", "character", ["30k"], ["加罗", "Garro"])
bequin = entity("beta-bequin", "贝塔·贝奎因", "Beta Bequin", "character", ["40k"], ["贝奎因", "Bequin", "Beta"])
drekki = entity("drekki-flynt", "德雷基·弗林特", "Drekki Flynt", "character", ["aos"], ["德雷基", "Drekki"])
kharadron = entity("kharadron-overlords", "卡拉德隆霸主", "Kharadron Overlords", "faction", ["aos"], ["卡拉德隆", "Kharadron"])

for key, title, zh in [("skavenslayer", "Skavenslayer", "鼠人杀手"), ("daemonslayer", "Daemonslayer", "恶魔杀手")]:
    work(key, title, zh, "fantasy", "William King", "Gotrek & Felix", [gf1],
         "William King 著；《Gotrek & Felix》系列作品，出版方第一部合订本收录。",
         [relation(gotrek, gf1), relation(felix, gf1)])

work("horus-rising", "Horus Rising", "战锤·荷鲁斯之乱：荷鲁斯崛起", "30k", "Dan Abnett", "The Horus Heresy", [hr, hrzh],
     "Dan Abnett 著；荷鲁斯之乱系列开篇，已核实赵笛翻译的正式中文版本。", [relation(horus, hrzh)],
     [edition("horus-rising-en-9781836093145", "en", "Horus Rising", hr, "9781836093145"),
      edition("horus-rising-zh-9787534188541", "zh-CN", "战锤·荷鲁斯之乱：荷鲁斯崛起", hrzh, "9787534188541", "赵笛", "浙江科学技术出版社")],
     sequence=1, official=True, aliases=["荷鲁斯崛起", "荷鲁斯之乱第一部"])
work("false-gods", "False Gods", "战锤·荷鲁斯之乱：伪神", "30k", "Graham McNeill", "The Horus Heresy", [fg, fgs, fgzh],
     "Graham McNeill 著；荷鲁斯之乱系列第 2 部，已核实赵笛翻译的正式中文版本。",
     [relation(horus, fgs), relation(sons_horus, fgs, "setting")],
     [edition("false-gods-en-9781849707466", "en", "False Gods", fg, "9781849707466"),
      edition("false-gods-zh-9787534188565", "zh-CN", "战锤·荷鲁斯之乱：伪神", fgzh, "9787534188565", "赵笛", "浙江科学技术出版社")], sequence=2, official=True, aliases=["伪神"])
work("soul-wars", "Soul Wars", "灵魂战争", "aos", "Josh Reynolds", "Soul Wars", [sw],
     "Josh Reynolds 著；Age of Sigmar 小说，出版方介绍关联纳迦什与风暴铸造者。",
     [relation(nagash, sw, "major_support"), relation(stormcast, sw, "setting")],
     [edition("soul-wars-en-9781784969899", "en", "Soul Wars", sw, "9781784969899")])
work("elemental-council", "Elemental Council", "元素议会", "40k", "Noah Van Nguyen", None, [ec],
     "Noah Van Nguyen 著；以钛帝国议会成员为主要对象的 Warhammer 40,000 小说。", [relation(tau, ec, "setting")],
     [edition("elemental-council-en-9781836091899", "en", "Elemental Council", ec, "9781836091899")])

for key, title, zh, author, origin, volume in [
    ("elfslayer", "Elfslayer", "精灵杀手", "Nathan Long", gf4, "第四"),
    ("shamanslayer", "Shamanslayer", "萨满杀手", "Nathan Long", gf4, "第四"),
    ("zombieslayer", "Zombieslayer", "僵尸杀手", "Nathan Long", gf4, "第四"),
    ("city-of-the-damned", "City of the Damned", "诅咒之城", "David Guymer", gf6, "第六"),
    ("kinslayer", "Kinslayer", "弑亲者", "David Guymer", gf6, "第六"),
    ("slayer", "Slayer", "屠夫", "David Guymer", gf6, "第六"),
]:
    work(key, title, zh, "fantasy", author, "Gotrek & Felix", [origin],
         f"{author} 著；《Gotrek & Felix》系列作品，出版方{volume}部合订本收录。",
         [relation(gotrek, origin), relation(felix, origin)])

for key, title, zh, series, relations in [
    ("plague-garden", "Plague Garden", "瘟疫花园", "Hallowed Knights", [relation(hallowed, jr, "setting")]),
    ("black-pyramid", "Black Pyramid", "黑色金字塔", "Hallowed Knights", [relation(hallowed, jr, "setting")]),
    ("nagash-the-undying-king", "Nagash: The Undying King", "纳迦什：不死之王", None, []),
    ("shadespire-the-mirrored-city", "Shadespire: The Mirrored City", "暗影之城：镜像之城", None, []),
    ("spear-of-shadows", "Eight Lamentations: Spear of Shadows", "八重哀歌：暗影之矛", "Eight Lamentations", []),
]:
    work(key, title, zh, "aos", "Josh Reynolds", series, [jr],
         "Josh Reynolds 著；出版方作者书目确认的 Age of Sigmar 小说。", relations)

work("ghoulslayer", "Ghoulslayer", "食尸鬼杀手", "aos", "Darius Hinks", "Gotrek", [gh, gmc],
     "Darius Hinks 著；高崔克在 Age of Sigmar 背景下的小说，马蕾奈斯同行。",
     [relation(gotrek, gh), relation(maleneth, gh, "major_support")],
     [edition("ghoulslayer-en-9781789990553", "en", "Ghoulslayer", gh, "9781789990553")])
for key, title, zh in [("gitslayer", "Gitslayer", "地精杀手"), ("soulslayer", "Soulslayer", "灵魂杀手")]:
    work(key, title, zh, "aos", "Darius Hinks", "Gotrek", [gm, gmc],
         "Darius Hinks 著；出版方作者介绍列明的高崔克 Age of Sigmar 小说。", [relation(gotrek, gm)])

work("galaxy-in-flames", "Galaxy in Flames", "战锤·荷鲁斯之乱：燃烧的银河", "30k", "Ben Counter", "The Horus Heresy", [gi, gizh],
     "Ben Counter 著；荷鲁斯之乱系列第 3 部，已核实赵笛翻译的正式中文版本。", editions=[
         edition("galaxy-in-flames-en-9781849707534", "en", "Galaxy in Flames", gi, "9781849707534"),
         edition("galaxy-in-flames-zh-9787534188558", "zh-CN", "战锤·荷鲁斯之乱：燃烧的银河", gizh, "9787534188558", "赵笛", "浙江科学技术出版社")],
     sequence=3, official=True, aliases=["燃烧的银河", "银河烈焰"])
work("legion", "Legion", "军团", "30k", "Dan Abnett", "The Horus Heresy", [le],
     "Dan Abnett 著；荷鲁斯之乱系列第 7 部，出版方说明聚焦阿尔法军团。", [relation(alpha, le, "setting")],
     [edition("legion-en-9781849708067", "en", "Legion", le, "9781849708067")], sequence=7)
work("scars", "Scars", "疤痕", "30k", "Chris Wraight", "The Horus Heresy", [sc],
     "Chris Wraight 著；荷鲁斯之乱系列第 28 部，关联察合台可汗与白色伤疤。",
     [relation(khan, sc), relation(white, sc, "setting")],
     [edition("scars-en-9781849707503", "en", "Scars", sc, "9781849707503")], sequence=28)
work("a-thousand-sons", "A Thousand Sons", "战锤·荷鲁斯之乱：千子", "30k", "Graham McNeill", "The Horus Heresy", [ts, tszh],
     "Graham McNeill 著；荷鲁斯之乱系列第 12 部，关联马格努斯与千子军团，已有核实中文译本。",
     [relation(magnus, ts), relation(thousand, ts, "setting")],
     [edition("a-thousand-sons-en-9781849708111", "en", "A Thousand Sons", ts, "9781849708111", publisher="Black Industries"),
      edition("a-thousand-sons-zh-9787534196577", "zh-CN", "战锤·荷鲁斯之乱：千子", tszh, "9787534196577", "赵笛", "浙江科学技术出版社")],
     sequence=12, official=True, aliases=["千子"])

for key, title, zh, origin, isbn, number in [
    ("xenos", "Xenos", "异形", xe, "9781849708722", 1),
    ("malleus", "Malleus", "魔锤", ma, "9781849709613", 2),
    ("hereticus", "Hereticus", "异端", he, "9781849709651", None),
]:
    work(key, title, zh, "40k", "Dan Abnett", "Eisenhorn", [origin, eis],
         "Dan Abnett 著；《Eisenhorn》系列作品，围绕审判官格雷戈尔·艾森霍恩。",
         [relation(eisenhorn, eis), relation(inquisition, eis, "setting")],
         [edition(f"{key}-en-{isbn}", "en", title, origin, isbn)], sequence=number)
for key, title, zh in [
    ("ravenor", "Ravenor", "拉文诺"),
    ("ravenor-returned", "Ravenor Returned", "拉文诺归来"),
    ("ravenor-rogue", "Ravenor Rogue", "拉文诺叛逆"),
]:
    work(key, title, zh, "40k", "Dan Abnett", "Ravenor", [rav],
         "Dan Abnett 著；出版方《Ravenor》合订本收录的审判官拉文诺系列小说。",
         [relation(ravenor, rav), relation(inquisition, rav, "setting")])

# M5 additions: original bibliographic summaries; Chinese labels are working titles.
work("dark-imperium", "Dark Imperium", "黑暗帝国", "40k", "Guy Haley", "Dark Imperium", [dark_preview, guy_haley],
     "Guy Haley 著；《Dark Imperium》三部曲的同名小说，关联基里曼在 40K 背景下的故事。",
     [relation(guilliman, dark_preview)], aliases=["暗黑帝国"])
work("plague-war", "Plague War", "瘟疫战争", "40k", "Guy Haley", "Dark Imperium", [pw, dark_preview],
     "Guy Haley 著；《Dark Imperium》第 2 部，围绕基里曼与莫塔里安、死亡守卫的冲突。",
     [relation(guilliman, pw), relation(mortarion, pw, "major_support"), relation(death_guard, pw, "setting")],
     [edition("plague-war-en-9781800261235", "en", "Plague War", pw, "9781800261235")], sequence=2)
work("godblight", "Godblight", "神疫", "40k", "Guy Haley", "Dark Imperium", [godblight, dark_preview],
     "Guy Haley 著；《Dark Imperium》第 3 部，延续基里曼与莫塔里安在奥特拉玛的对抗。",
     [relation(guilliman, godblight), relation(mortarion, godblight, "major_support")],
     [edition("godblight-en-9781800262034", "en", "Godblight", godblight, "9781800262034")], sequence=3)
work("pariah", "Pariah", "贱民", "40k", "Dan Abnett", "Bequin", [bequin_followup, inquisitor_guide],
     "Dan Abnett 著；贝奎因系列的开篇小说，采用贝塔·贝奎因视角，属于审判庭题材。",
     [relation(bequin, bequin_followup), relation(inquisition, bequin_followup, "setting")], sequence=1)
work("penitent", "Penitent", "忏悔者", "40k", "Dan Abnett", "Bequin", [penitent, bequin_followup],
     "Dan Abnett 著；贝奎因系列第 2 部，贝奎因与艾森霍恩、拉文诺的故事在此交汇。",
     [relation(bequin, bequin_followup), relation(eisenhorn, penitent, "major_support"),
      relation(ravenor, penitent, "major_support"), relation(inquisition, penitent, "setting")],
     [edition("penitent-en-9781800260382", "en", "Penitent", penitent, "9781800260382")], sequence=2)
for key, title, zh in [
    ("the-arkanauts-oath", "The Arkanaut’s Oath", "空航者之誓"),
    ("the-ghosts-of-barak-minoz", "The Ghosts of Barak-Minoz", "巴拉克米诺兹的幽灵"),
]:
    work(key, title, zh, "aos", "Guy Haley", "Drekki Flynt", [guy_haley, drekki_followup],
         "Guy Haley 著；以卡拉德隆霸主角色德雷基·弗林特为主角的 Age of Sigmar 小说。",
         [relation(drekki, drekki_followup), relation(kharadron, drekki_followup, "setting")])
work("the-flight-of-the-eisenstein", "The Flight of the Eisenstein", "艾森斯坦号的逃亡", "30k", "James Swallow", "The Horus Heresy", [james_swallow, eisenstein_saga],
     "James Swallow 著；荷鲁斯之乱背景下以死亡守卫军官纳撒尼尔·加罗为主要人物的长篇小说。",
     [relation(garro, eisenstein_saga), relation(death_guard, eisenstein_saga, "setting")],
     aliases=["艾森斯坦号逃亡", "Flight of the Eisenstein"])


def write():
    out = {"schemaVersion": 1, "datasetVersion": "2026-10-22.m5", "sources": SOURCES, "entities": ENTITIES, "works": WORKS}
    target = Path(__file__).with_name("catalogue.v1.json")
    target.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"path": str(target), "works": len(WORKS), "sources": len(SOURCES), "entities": len(ENTITIES)}, ensure_ascii=False))


if __name__ == "__main__":
    write()
