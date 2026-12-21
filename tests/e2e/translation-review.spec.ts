import { expect, test } from "@playwright/test";
import { click, enter, fits, jobFixture, jobId, jobPath } from "./translation-fixture";

test.use({trace:"off",screenshot:"off",video:"off"});

test("CSV conflicts block publishing and every change invalidates the preview",async({page})=>{
  await enter(page);
  let saves=0;
  await page.route("**/api/v1/me/glossaries/import",route=>{
    const request=route.request();
    expect(request.headers()["x-csrf-token"]).toBe("fixture");
    const {dryRun,csv}=request.postDataJSON();
    if (!dryRun) saves++;
    const conflicts=csv.includes("异译") ? ["Horus"] : [];
    return route.fulfill({json:{added:0,changed:1,unchanged:0,conflicts,version:dryRun?null:"personal-v2"}});
  });
  await page.goto("/glossary");
  await click(page,"个人词表");
  const text=page.getByRole("textbox",{name:"CSV 内容",exact:true});
  await text.fill("original,translation,universe\nHorus,荷鲁斯,30k\nHorus,异译,30k");
  await click(page,"预览差异");
  await expect(page.getByText(/存在冲突/)).toBeVisible();
  const save=page.getByRole("button",{name:"保存新版本",exact:true});
  await expect(save).toBeDisabled();
  await text.fill("original,translation,universe\nHorus,荷鲁斯,30k");
  await click(page,"预览差异");
  await expect(save).toBeEnabled();
  await text.fill("original,translation,universe\nDeath Guard,死亡守卫,40k");
  await expect(save).toBeDisabled();
  await click(page,"预览差异");
  await save.click();
  await expect(page.getByText(/已保存词表/)).toBeVisible();
  expect(saves).toBe(1);
  await page.setViewportSize({width:320,height:780});
  await fits(page);
});

test("accept one candidate, retain other edits, exclude locks and download authorized notes",async({page})=>{
  const state=await jobFixture(page);
  Object.assign(state.rows[0],{target:"经人工核对的段落",locked:true,editVersion:2});
  Object.assign(state.rows[1],{candidate:"轨道星图",editVersion:3,
    findings:[{severity:"error",message:"请核对专名",reason:null,code:"NAME"}]});
  await page.route("**"+jobPath+"/segments/1/revise",route=>{
    expect(route.request().postDataJSON()).toEqual({action:"accept",baseVersion:3});
    Object.assign(state.rows[1],{candidate:null,editVersion:4,target:"轨道星图",findings:[]});
    return route.fulfill({json:{version:4}});
  });
  await page.route("**"+jobPath+"/impact",route=>{
    expect(route.request().postDataJSON()).toEqual({termIds:["horus-lupercal-30k"],glossaryVersion:"warhammer-1"});
    return route.fulfill({json:{ordinals:[1,2],lockedOrdinals:[0]}});
  });
  await page.route("**"+jobPath+"/export?format=notes",route=>route.fulfill({json:{
    content:"仅供测试",filename:"synthetic-notes.txt",mediaType:"text/plain"}}));
  await page.goto("/translations/"+jobId);
  const row=page.locator('[data-ordinal="1"]');
  await row.getByRole("button",{name:"修订",exact:true}).click();
  await expect(row.getByRole("button",{name:"标为已审"})).toBeDisabled();
  await click(page,"接受候选");
  await expect(row.getByRole("button",{name:"接受候选"})).toHaveCount(0);
  await expect(row).toContainText("轨道星图");
  await expect(page.locator('[data-ordinal="0"]')).toContainText("经人工核对的段落");
  await click(page,"按术语重译");
  await page.getByRole("checkbox",{name:/Horus Lupercal/}).check();
  await click(page,"预览影响范围");
  await expect(page.getByText("可重译 2 段 · 排除锁定 1 段")).toBeVisible();
  await page.getByLabel("导出格式").selectOption("notes");
  const download=page.waitForEvent("download");
  await click(page,"导出文件");
  expect((await download).suggestedFilename()).toBe("synthetic-notes.txt");
  await page.setViewportSize({width:320,height:720});
  await fits(page);
});
