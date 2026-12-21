import { expect, test } from "@playwright/test";
import {click, fits, jobFixture, jobPath, jobsPath, revisionId, expiresAt} from "./translation-fixture";

test.use({trace:"off",video:"off",screenshot:"off"});

test("opt-in upload and quote, double-click, progress, refresh and pause",async({page})=>{
  const state=await jobFixture(page);
  let granted=false, starts=0;
  const capabilities={model:state.job.model,provider:"ollama",tariffVersion:"local-v1"};
  await page.route("**"+jobsPath+"/capabilities?*",route=>route.fulfill({json:{...capabilities,
    enabled:true,canTranslate:granted,canExport:true}}));
  await page.route("**"+jobsPath+"/quote",route=>{
    const body=route.request().postDataJSON();
    expect(body).toMatchObject({revisionId,scope:"chapter",chapter:0,glossaryVersion:"warhammer-1"});
    return route.fulfill({json:{...body,...capabilities,quoteId:revisionId,segments:21,currency:"CNY",
      expiresAt:expiresAt(),estimatedTokens:105,maxCost:"0"}});
  });
  Object.assign(state.job,{status:"running",completed:3});
  await page.route("**"+jobsPath,route=>{
    if(route.request().method()==="GET")return route.fulfill({json:{items:[state.job]}});
    const body=route.request().postDataJSON();
    expect(body.quoteId).toBe(revisionId);
    expect(body.consent).toBe(true);
    expect(body.idempotencyKey).toBeTruthy();
    starts++;
    return route.fulfill({json:state.job});
  });
  await page.route("**"+jobPath+"/control",route=>{
    expect(route.request().postDataJSON()).toEqual({action:"pause",expectedVersion:2});
    Object.assign(state.job,{status:"paused",version:3});
    return route.fulfill({json:state.job});
  });
  await page.goto("/library");
  await expect(page.getByRole("checkbox",{name:/允许本机模型翻译/})).not.toBeChecked();
  await click(page,"逐章阅读");
  await expect(page.getByText("Test chart 1",{exact:true})).toBeVisible();
  const open=page.getByRole("button",{name:"英译中",exact:true});
  await expect(open).toHaveCount(0);
  await click(page,"关闭阅读");
  granted=true;
  await click(page,"逐章阅读");
  await open.click();
  await click(page,"预估用量");
  const start=page.getByRole("button",{name:"开始翻译",exact:true});
  await expect(start).toBeDisabled();
  await page.getByRole("checkbox",{name:/确认使用本机模型/}).check();
  await start.evaluate((btn:HTMLButtonElement)=>{btn.click();btn.click()});
  await page.waitForURL("**/translations/"+state.job.jobId);
  await page.reload();
  await click(page,"暂停");
  await expect(page.getByText("已暂停",{exact:true}).first()).toBeVisible();
  expect(starts).toBe(1);
  await fits(page);
});
