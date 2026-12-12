-- Version IDs are append-only. Personal versions reference one frozen public release.
CREATE TABLE glossary_versions (
    version_id VARCHAR(120) PRIMARY KEY,
    owner_account_id VARCHAR(36) REFERENCES accounts(id) ON DELETE CASCADE,
    base_version VARCHAR(120) REFERENCES glossary_versions(version_id),
    payload TEXT NOT NULL,
    published_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((owner_account_id IS NULL AND base_version IS NULL)
        OR (owner_account_id IS NOT NULL AND base_version IS NOT NULL))
);
CREATE INDEX glossary_owner ON glossary_versions(owner_account_id);
-- Bind the universe once so subsequent catalogue corrections cannot change a replay.
ALTER TABLE document_revisions ADD COLUMN glossary_universe VARCHAR(16);
UPDATE document_revisions SET glossary_universe=(SELECT category FROM works WHERE works.id=document_revisions.work_id)
    WHERE work_id IS NOT NULL;

-- Frozen from catalogue.v1.json 2026-10-22.m5. References establish the entity,
-- not an official Chinese translation or a licence to process prose.
INSERT INTO glossary_versions(version_id,payload) VALUES('warhammer-1','[
  {"id":"gotrek-gurnisson-fantasy","original":"Gotrek Gurnisson","translation":"高崔克·葛尼森","aliases":["高崔克","Gotrek"],"universe":"fantasy","faction":null,"workId":null,"status":"working","sourceIds":["ss-gotrek-first","ss-gotrek-fourth","ss-gotrek-sixth"]},
  {"id":"gotrek-gurnisson-aos","original":"Gotrek Gurnisson","translation":"高崔克·葛尼森","aliases":["高崔克","Gotrek"],"universe":"aos","faction":null,"workId":null,"status":"working","sourceIds":["ss-ghoulslayer","ss-gotrek-maleneth"]},
  {"id":"felix-jaeger-fantasy","original":"Felix Jaeger","translation":"菲利克斯·耶格尔","aliases":["菲利克斯","Felix"],"universe":"fantasy","faction":null,"workId":null,"status":"working","sourceIds":["ss-gotrek-first","ss-gotrek-fourth","ss-gotrek-sixth"]},
  {"id":"horus-lupercal-30k","original":"Horus Lupercal","translation":"荷鲁斯","aliases":["Horus","卢佩卡尔"],"universe":"30k","faction":null,"workId":null,"status":"working","sourceIds":["douban-horus-rising-zh","ss-false-gods-saga"]},
  {"id":"nagash-aos","original":"Nagash","translation":"纳迦什","aliases":["不死之王"],"universe":"aos","faction":null,"workId":null,"status":"working","sourceIds":["ss-soul-wars"]},
  {"id":"stormcast-eternals-aos","original":"Stormcast Eternals","translation":"风暴铸造者","aliases":["雷铸神兵","暴风铸造者","Stormcast"],"universe":"aos","faction":"stormcast-eternals","workId":null,"status":"working","sourceIds":["ss-soul-wars"]},
  {"id":"tau-empire-40k","original":"T''au Empire","translation":"钛帝国","aliases":["钛族","Tau","T''au"],"universe":"40k","faction":"tau-empire","workId":null,"status":"working","sourceIds":["ss-elemental-council"]},
  {"id":"gregor-eisenhorn-40k","original":"Gregor Eisenhorn","translation":"格雷戈尔·艾森霍恩","aliases":["艾森霍恩","艾森豪恩","Eisenhorn"],"universe":"40k","faction":null,"workId":null,"status":"working","sourceIds":["ss-eisenhorn-omnibus","ss-penitent"]},
  {"id":"gideon-ravenor-40k","original":"Gideon Ravenor","translation":"吉迪恩·拉文诺","aliases":["拉文诺","Ravenor"],"universe":"40k","faction":null,"workId":null,"status":"working","sourceIds":["ss-penitent","ss-ravenor-omnibus"]},
  {"id":"inquisition-40k","original":"Inquisition","translation":"审判庭","aliases":["帝国审判庭","Inquisitors"],"universe":"40k","faction":"inquisition","workId":null,"status":"working","sourceIds":["ss-eisenhorn-omnibus","ss-penitent","ss-ravenor-omnibus","wc-bequin-follow-up"]},
  {"id":"alpha-legion-30k","original":"Alpha Legion","translation":"阿尔法军团","aliases":["阿尔法","Alpha"],"universe":"30k","faction":"alpha-legion","workId":null,"status":"working","sourceIds":["ss-legion"]},
  {"id":"white-scars-30k","original":"White Scars","translation":"白色伤疤","aliases":["白疤","白疤军团"],"universe":"30k","faction":"white-scars","workId":null,"status":"working","sourceIds":["ss-scars"]},
  {"id":"jaghatai-khan-30k","original":"Jaghatai Khan","translation":"察合台可汗","aliases":["察合台","可汗","Khan"],"universe":"30k","faction":null,"workId":null,"status":"working","sourceIds":["ss-scars"]},
  {"id":"thousand-sons-30k","original":"Thousand Sons","translation":"千子军团","aliases":["千子"],"universe":"30k","faction":"thousand-sons","workId":null,"status":"working","sourceIds":["ss-a-thousand-sons"]},
  {"id":"magnus-the-red-30k","original":"Magnus the Red","translation":"马格努斯","aliases":["红色马格努斯","Magnus"],"universe":"30k","faction":null,"workId":null,"status":"working","sourceIds":["ss-a-thousand-sons"]},
  {"id":"sons-of-horus-30k","original":"Sons of Horus","translation":"荷鲁斯之子","aliases":["第十六军团","XVI Legion"],"universe":"30k","faction":"sons-of-horus","workId":null,"status":"working","sourceIds":["ss-false-gods-saga"]},
  {"id":"hallowed-knights-aos","original":"Hallowed Knights","translation":"圣锤骑士","aliases":["神圣骑士","圣洁骑士"],"universe":"aos","faction":"hallowed-knights","workId":null,"status":"working","sourceIds":["ss-josh-reynolds"]},
  {"id":"maleneth-witchblade-aos","original":"Maleneth Witchblade","translation":"马蕾奈斯·巫刃","aliases":["Maleneth","马蕾奈斯"],"universe":"aos","faction":null,"workId":null,"status":"working","sourceIds":["ss-ghoulslayer"]},
  {"id":"roboute-guilliman-40k","original":"Roboute Guilliman","translation":"罗伯特·基里曼","aliases":["基里曼","Guilliman"],"universe":"40k","faction":null,"workId":null,"status":"working","sourceIds":["ss-godblight","ss-plague-war","wc-dark-imperium-preview"]},
  {"id":"mortarion-40k","original":"Mortarion","translation":"莫塔里安","aliases":["莫塔利安"],"universe":"40k","faction":null,"workId":null,"status":"working","sourceIds":["ss-godblight","ss-plague-war"]},
  {"id":"death-guard-30k","original":"Death Guard","translation":"死亡守卫","aliases":["死亡守卫军团"],"universe":"30k","faction":"death-guard","workId":null,"status":"working","sourceIds":["wc-flight-eisenstein-saga"]},
  {"id":"death-guard-40k","original":"Death Guard","translation":"死亡守卫","aliases":["死亡守卫军团"],"universe":"40k","faction":"death-guard","workId":null,"status":"working","sourceIds":["ss-plague-war"]},
  {"id":"nathaniel-garro-30k","original":"Nathaniel Garro","translation":"纳撒尼尔·加罗","aliases":["加罗","Garro"],"universe":"30k","faction":null,"workId":null,"status":"working","sourceIds":["wc-flight-eisenstein-saga"]},
  {"id":"beta-bequin-40k","original":"Beta Bequin","translation":"贝塔·贝奎因","aliases":["贝奎因","Bequin","Beta"],"universe":"40k","faction":null,"workId":null,"status":"working","sourceIds":["wc-bequin-follow-up"]},
  {"id":"drekki-flynt-aos","original":"Drekki Flynt","translation":"德雷基·弗林特","aliases":["德雷基","Drekki"],"universe":"aos","faction":null,"workId":null,"status":"working","sourceIds":["wc-drekki-follow-up"]},
  {"id":"kharadron-overlords-aos","original":"Kharadron Overlords","translation":"卡拉德隆霸主","aliases":["卡拉德隆","Kharadron"],"universe":"aos","faction":"kharadron-overlords","workId":null,"status":"working","sourceIds":["wc-drekki-follow-up"]}
]');
