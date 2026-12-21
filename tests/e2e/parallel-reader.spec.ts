import {expect,test} from "@playwright/test";
import {click, fits, jobFixture, jobId, jobPath} from "./translation-fixture";

test.use({trace:"off",video:"off",screenshot:"off"});
test("parallel reader keeps anchors across modes, pages and missing translations",async({page})=>{
  const state=await jobFixture(page);
  state.job.canExport=false;
  Object.assign(state.rows[1],{target:null,targetIds:[]});
  await page.goto("/translations/"+jobId);
  const row=(index:number)=>page.locator('[data-ordinal="'+index+'"]');
  await expect(row(1)).toContainText("暂无译文");
  await expect(row(2)).toContainText("星图 3");
  await row(2).getByText("星图 3",{exact:true}).click();
  await click(page,"中文");
  await click(page,"增大字号");
  await expect(row(2)).toHaveAttribute("aria-current","location");
  await click(page,"添加书签");
  await click(page,"下一页");
  await expect(row(20)).toBeVisible();
  await page.getByLabel("对照书签").selectOption("2");
  await expect(row(2)).toHaveAttribute("aria-current","location");
  await click(page,"对照");
  await row(2).focus();
  await page.keyboard.press("ArrowDown");
  await expect(row(3)).toHaveAttribute("aria-current","location");
  await page.setViewportSize({width:320,height:760});
  await fits(page);
  await expect(page.getByRole("button",{name:"导出文件"})).toHaveCount(0);
  await page.route("**"+jobPath,r=>r.fulfill({status:404,json:{}}));
  await page.evaluate(()=>window.dispatchEvent(new Event("focus")));
  await expect(row(3)).toHaveCount(0);
});

test("book chapter index and one-to-many alignment preserve target IDs across pages",async({page})=>{
  const state=await jobFixture(page);
  state.job.scope="book";
  state.rows[19].targetIds=[19,20];
  state.rows[20].targetIds=[];
  await page.route("**"+jobPath+"/chapters",route=>route.fulfill({json:{items:[
    {chapter:0,ordinal:0},{chapter:1,ordinal:19}
  ]}}));
  await page.goto("/translations/"+jobId);
  await page.getByLabel("按章节或页码定位").selectOption("19");
  const row=page.locator('[data-ordinal="19"]');
  await expect(row).toHaveAttribute("aria-current","location");
  await expect(row).toContainText("星图 20");
  await expect(row).toContainText("星图 21");
  await click(page,"定位译段 21 →");
  await expect(page.locator('[data-ordinal="20"]')).toContainText("待对齐");
});

test("do not discard an unsaved draft after a concurrent revision or silently overwrite it",async({page})=>{
  const state=await jobFixture(page);
  let saves=0;
  await page.route("**"+jobPath+"/segments/0/revise",route=>{
    saves++;
    return route.fulfill({status:409,json:{}});
  });
  await page.goto("/translations/"+jobId);
  const row=page.locator('[data-ordinal="0"]');
  await row.getByRole("button",{name:"修订",exact:true}).click();
  const draft=row.getByRole("textbox",{name:"本段译稿"});
  await draft.fill("本地待核对草稿");
  Object.assign(state.rows[0],{editVersion:1,target:"新译文"});
  await click(page,"保存改译");
  await expect(row.getByRole("alert")).toContainText("保留草稿");
  await click(page,"核对最新版本");
  await expect(row.getByRole("button",{name:"保存改译"})).toBeDisabled();
  await expect(draft).toHaveValue("本地待核对草稿");
  await click(page,"放弃草稿并读取新版");
  await expect(draft).toHaveValue("新译文");
  expect(saves).toBe(1);
});
