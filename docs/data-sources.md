# M5 书目与阅读路线：范围、来源与核查记录

书目文件：`data/catalogue.v1.json`。路线文件：`data/reading-routes.v1.json`。当前版本均为 `2026-10-22.m5`。字段级核查记录位于 `data/source-audit.m5.json`。

## 覆盖口径

当前包含 **38 部独立长篇小说、35 个来源记录、24 个检索实体、63 条作品与实体关系、19 个明确版本记录**，以及覆盖四类背景的 **7 条阅读路线、19 个步骤**。M5 在原有 30 部上新增 8 部，未将合集重复计为作品。

| 入口 | 独立作品 | 已核实正式中文译本的作品 |
| --- | ---: | ---: |
| 中古 / Fantasy | 8 | 0 |
| Age of Sigmar | 11 | 0 |
| 30K | 7 | 4 |
| 40K | 12 | 0 |

这是一批经过来源核对的开发种子，不是全量目录，也不是随机生成的虚构书目。未核实中文版本表示本轮证据尚未补全，**不表示该作品不存在中文译本**。站内可阅读全文数量为 0。

每个作品是独立叙事作品；不同 ISBN 不重复计为新作品。部分作品由出版方合订本的内容清单确证，但合订本本身没有再次加入 `works`。合订本的 ISBN 没有冒充所收录单篇的 ISBN。`Trollslayer` 的作品形式需进一步核对，因此没有为了凑满数量而按长篇小说导入。

## 核查方式与准确性边界

初始书目于 2026-10-20 核对 Simon & Schuster 的出版方 / 发行方书目页面及豆瓣阅读正式出版信息。M5 于 2026-10-22 打开出版方和 Warhammer Community 官方页面，核实新增作品及路线顺序，并复核参与路线的相关来源。JSON 内的 `checkedAt` 记录核查日，不是出版社授权日；未重新核查的旧来源保留原日期。

- 使用出版方作者介绍确认的作品，只写作者、标题、背景和明确说明的系列归属，没有据此补写情节或推断单行本 ISBN。
- `introStatus=bibliographic` 的短句是书目事实说明，不是小说情节摘要，也不是独立文学评审。
- `reviewStatus=source_checked` 表示本轮核对了关系来源；**尚未经过另一位独立人工标注者复核**，不能将这些关系作为正式的人类金标准测试集。
- `sequence` 仅在来源明确给出系列编号时填写；其他条目为 `null`。它不是故事时间排序，也不是已计算好的阅读路线。
- `year` 暂统一为 `null`，避免把当前零售版本 / 合订本的出版年错当作品首发年。
- 人物与派系中文显示名、别名用于检索，未宣称均为官方中文术语。除 4 个已核实正式中文书名外，中文书名均明确标记为 `working`。
- `access=external` 表示提供外部信息 / 获取页面，不保证实时库存、价格、地区可购性，也不代表用户已购买。

## M5 新增作品与字段证据

以下中文显示名均为工作译名，8 部新增作品均没有在本轮取得可登记的正式中文版本证据。书目概述为原创事实短句，未复制出版方简介。

| 作品 | 分类 / 作者 | 系列及数字编号 | 本轮采纳的主要证据 |
| --- | --- | --- | --- |
| Dark Imperium | 40K / Guy Haley | Dark Imperium；`sequence=null` | [官方三部曲介绍](https://www.warhammer-community.com/en-gb/articles/xZPhMPFN/the-warhammer-preview-online-black-library/)确认书名、作者、40K 背景、基里曼及前后作关系；未据排列顺序回填单独编号 |
| Plague War | 40K / Guy Haley | Dark Imperium；第 2 部 | [出版方作品页](https://www.simonandschuster.com/books/Plague-War/Guy-Haley/Warhammer-40-000/9781800261235)明确编号、基里曼、莫塔里安、死亡守卫；英文 ISBN 9781800261235 |
| Godblight | 40K / Guy Haley | Dark Imperium；第 3 部 | [出版方作品页](https://www.simonandschuster.com/books/Godblight/Guy-Haley/Dark-Imperium/9781800262034)明确编号、基里曼、莫塔里安；英文 ISBN 9781800262034 |
| Pariah | 40K / Dan Abnett | Bequin；第 1 部 | [官方前后作介绍](https://www.warhammer-community.com/en-gb/articles/wu7evagU/watch-dan-abnett-shed-new-light-on-eisenhorn-ravenor-and-the-long-awaited-release-of-penitent/)确认贝塔·贝奎因视角；[官方书目导览](https://www.warhammer-community.com/en-gb/articles/4rRrvgp3/inquisitor-fiction-infiltrate-the-archives-for-top-secret-titles-from-black-library/)明确系列以 Pariah 开始 |
| Penitent | 40K / Dan Abnett | Bequin；第 2 部 | [出版方作品页](https://www.simonandschuster.com/books/Penitent/Dan-Abnett/Warhammer-40-000/9781800260382)明确 Bequin Saga 第 2 部、艾森霍恩与拉文诺等人物；英文 ISBN 9781800260382 |
| The Arkanaut’s Oath | AOS / Guy Haley | Drekki Flynt；`sequence=null` | [出版方作者书目](https://www.simonandschuster.com/authors/Guy-Haley/501916882)明确长篇与系列人物；[官方后续作品介绍](https://www.warhammer-community.com/en-gb/articles/mYgo9Ume/codewright-consults-our-kharadron-legal-expert-addresses-drekki-flynt-vs-everyone/)确认前作关系和卡拉德隆背景 |
| The Ghosts of Barak-Minoz | AOS / Guy Haley | Drekki Flynt；`sequence=null` | 同一出版方作者书目确认类型；官方介绍说明德雷基在此回归，未据此补写数字编号 |
| The Flight of the Eisenstein | 30K / James Swallow | The Horus Heresy；`sequence=null` | [出版方作者书目](https://www.simonandschuster.com/authors/James-Swallow/525097988)明确标题、长篇与系列；[官方 Saga 版本介绍](https://www.warhammer-community.com/en-gb/articles/aplo2bxs/revealed-the-new-flight-of-the-eisenstein-cover-for-the-horus-heresy-saga/)确认加罗与死亡守卫 |

《The Flight of the Eisenstein》官方新版文章中的“第 4 部”特指精选 **The Horus Heresy Saga**。此次保留原系列归属，但不将精选版编号自动写入原系列编号字段。出版方对《Horus Rising》的作者介绍则另外明确其为原系列开篇，因此原有 `sequence=1` 保留。

新增 7 个检索实体：`roboute-guilliman`、`mortarion`、`death-guard`、`nathaniel-garro`、`beta-bequin`、`drekki-flynt`、`kharadron-overlords`。新增关系共 18 条，每条证据均属于对应作品的 `sourceIds`。贝塔·贝奎因没有因姓名相近而自动与其他人物合并；莫塔里安的分类仅录入本次已有直接作品关系的 40K。

## 阅读路线与顺序依据

路线是可追溯的书目整理。`publisher_series` 表示明确出版系列编号，`publisher_collection` 表示出版方列出的合集收录顺序，`editorial` 表示依据已核实关系给出的编辑建议。这三类都不等于官方剧情年代排序。

| 路线 ID | 作品顺序 | 顺序依据 | 范围边界 |
| --- | --- | --- | --- |
| `horus-opening` | Horus Rising → False Gods → Galaxy in Flames | `publisher_series`；三张作品页明确第 1、2、3 部 | 仅开篇三部，不覆盖整个荷鲁斯之乱 |
| `eisenhorn-core` | Xenos → Malleus → Hereticus | `publisher_collection`；[出版方合集介绍](https://www.simonandschuster.com/books/Eisenhorn-The-Omnibus/Dan-Abnett/Warhammer-40-000/9781789990546)的列出顺序 | 不含 The Magos 及附加短篇 |
| `ravenor-core` | Ravenor → Ravenor Returned → Ravenor Rogue | `publisher_collection`；[出版方合集介绍](https://www.simonandschuster.com/books/Ravenor-The-Omnibus/Dan-Abnett/Warhammer-40-000/9781836090915)的列出顺序 | 不含附加短篇 |
| `gotrek-maleneth` | Ghoulslayer → Gitslayer → Soulslayer | `publisher_collection`；[官方合集清单](https://www.warhammer-community.com/en-gb/articles/ndhfp4zl/sunday-preview-get-ready-for-the-black-library-celebration/)中三部长篇的相对顺序 | 不含该合集的中篇与短篇，不是完整人物时间线 |
| `gotrek-first-collection` | Skavenslayer → Daemonslayer | `publisher_collection`；[第一合集介绍](https://www.simonandschuster.com/books/Gotrek-and-Felix-The-First-Omnibus/William-King/Warhammer-Chronicles/9781784967857)的列出顺序 | **已收录长篇选读；缺 Trollslayer，非完整合集**。标题、简介、依据及首步骤均提示缺项 |
| `dark-imperium-trilogy` | Dark Imperium → Plague War → Godblight | `editorial`；官方三部曲介绍，加上后两部明确的编号 | 前后作证据支持本建议，不回填尚未独立核实的同名作品编号 |
| `drekki-flynt` | The Arkanaut’s Oath → The Ghosts of Barak-Minoz | `editorial`；官方介绍的前作 / 回归关系 | 不填数字编号，不声称完整人物时间线 |

每一步至少有一条证据，其 ID 同时出现在对应作品及路线的来源集合中。合集 ISBN 只用于识别来源页面，没有作为所收录独立长篇的版本 ISBN。没有为获得“中文可用”的路线而删除缺少已核实中文版本的步骤。

## 对旧数据的精确改动

与冻结的 `evaluation/fixtures/catalogue.m4.json` 相比：

- 旧 30 部作品没有删除、改名、调整类型或修改 `series`、`sequence`、关系、版本、中文状态、简介。
- `ghoulslayer`、`gitslayer`、`soulslayer` 这三部仅在 `sourceIds` 中增加 `wc-gotrek-maleneth-contents`，支持路线步骤证据。
- 9 个重新核查的旧来源仅更新 `checkedAt` 与 `notes`：`ss-horus-rising`、`ss-false-gods`、`ss-galaxy-in-flames`、`ss-gotrek-first`、`ss-eisenhorn-omnibus`、`ss-ravenor-omnibus`、`ss-gotrek-maleneth`、`ss-xenos`、`ss-malleus`。来源 URL、类型与权限保持不变；字段证据见 `source-audit.m5.json`。
- 新增 8 部作品、11 个来源、7 个实体、18 条关系和 3 个英文版本；已核实中文版本数量仍为 4，站内全文数量仍为 0。
- M4 评估快照保持冻结，当前目录扩充不会悄悄改变已发布的 M4 评估语料。

## 已核实中文版本

| 英文作品 | 正式中文书名 | 译者 | 出版社 | ISBN | 来源 |
| --- | --- | --- | --- | --- | --- |
| Horus Rising | 战锤·荷鲁斯之乱：荷鲁斯崛起 | 赵笛 | 浙江科学技术出版社 | 9787534188541 | [豆瓣阅读](https://read.douban.com/ebook/314020996/) |
| False Gods | 战锤·荷鲁斯之乱：伪神 | 赵笛 | 浙江科学技术出版社 | 9787534188565 | [豆瓣阅读](https://read.douban.com/ebook/314033505/?dcs=provider-63688047-%E6%B5%99%E7%89%88%E6%95%B0%E5%AA%92) |
| Galaxy in Flames | 战锤·荷鲁斯之乱：燃烧的银河 | 赵笛 | 浙江科学技术出版社 | 9787534188558 | [豆瓣阅读](https://read.douban.com/ebook/314027860/) |
| A Thousand Sons | 战锤·荷鲁斯之乱：千子 | 赵笛 | 浙江科学技术出版社 | 9787534196577 | [豆瓣阅读](https://read.douban.com/ebook/334149552/) |

### 发现的一处来源冲突

豆瓣阅读《伪神》的标题、作者、译者和 ISBN 相互对应，但简介中出现了与页面标示作者不同的作者姓名。此次仅采纳其书目字段，没有使用这一段剧情简介建立人物关系或生成内容。`false-gods` 的人物 / 派系证据来自另一个已经打开的出版方 `ss-false-gods-saga` 页面。来源有正式出版信息，并不意味着页面每一段内容都自动正确。

## 内容与用途边界

种子不包含小说正文、试读章节、封面文件、复制的营销简介或抓取网页全文。所有来源的 `embedding`、`llmContext`、`fullText` 均为 `false`，所有作品的 `siteReadable` 均为 `false`。

`permissions.metadata=true` 是“允许进入本项目事实性书目字段”的技术准入标记，**不是权利人授予的内容使用许可或法律结论**。公开上线、规模采集、使用创作性内容以及模型用途仍需分别确认适用条款与授权。不得据此开启正文阅读、向量化、生成上下文或训练。

Black Library 的部分页面在本轮返回 403。最终种子没有把这些无法读取的页面作为已读正文证据，改用能够打开的出版方和正式中文渠道页面。`notes` 字段保留具体来源的采纳范围。

## 重建与离线验证

```bash
python3 data/build_seed.py
python3 data/validate_seed.py
python3 data/validate_routes.py
python3 -m unittest discover -s data -p 'test_*.py' -v
```

书目离线验证覆盖唯一 ID、跨表引用、作品与实体分类一致性、ISBN-13 校验和、版本与中文标记一致性、HTTPS 来源、用途禁用状态和简介长度。路线验证进一步检查 20 条路线 / 每条 2–12 步上限、严格字段与唯一 ID、作品 / 实体分类、来源存在与 metadata 准入、步骤证据同时属于作品和路线。加载时拒绝重复 JSON 字段及超过 256 KiB 的路线文件。

10 个数据回归检查覆盖四类已发布路线，以及删除作品、错分类、重复作品、无关来源冒充证据、未披露步骤来源、空证据、撤回 metadata 准入、重复 JSON 字段等失败情况。结果记录在 `data/validation-report.json` 和 `data/reading-routes-validation.json`。这些检查验证数据完整性，不会伪装成外部网站可用性检查或独立文学事实评审。

## 后续数据工作

下一阶段应优先增加四分类的正式中文版本证据、补足没有实体标注的作品、给工作译名进行术语审校、将合集及包含关系建成专门表，并由独立读者审核一部分人物 / 派系相关程度。真实推荐评估应另行建立查询和人工相关性标签，不能直接把本种子的标注复写成测试答案并宣称高准确率。
