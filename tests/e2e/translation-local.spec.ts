import {expect,test} from "@playwright/test";
import {randomBytes} from "node:crypto";
import {click,fits} from "./translation-fixture";

test.use({trace:"off",video:"off",screenshot:"off"});
// Only register this test on an isolated stack with private imports and a local model.
if (process.env.LOREATLAS_OLLAMA_E2E==="1") {

test("translate a self-written chapter using the station's local model and revise the result",async({page},testInfo)=>{
  test.setTimeout(240_000);
  const origin=new URL(process.env.LOREATLAS_WEB_URL!).origin;
  const response=await page.request.post("/api/v1/auth/register",{
    headers:{Origin:origin},
    data:{username:"translator_"+randomBytes(6).toString("hex"),password:randomBytes(20).toString("hex")},
  });
  expect(response.status()).toBe(201);
  await page.goto("/glossary");
  await click(page,"个人词表");
  const sample=await page.request.get("/warhammer-terms.csv");
  expect(sample.status()).toBe(200);
  await page.locator("input[type=file]").setInputFiles({
    name:"reference.csv",mimeType:"text/csv",buffer:await sample.body(),
  });
  await expect(page.getByRole("textbox",{name:"CSV 内容"})).toHaveValue(/Space Marines,星际战士/);
  await click(page,"预览差异");
  await click(page,"保存新版本");
  await expect(page.getByText(/已保存词表/)).toBeVisible();
  const text="The Space Marines watched the stars above the fortress.\n\nAt dawn, a lone ship returned from the void.";
  await page.goto("/library");
  await page.locator("input[name=title]").fill("战锤 40,000 · 要塞晨星");
  await page.locator("input[type=file]").setInputFiles({name:"watch.txt",mimeType:"text/plain",buffer:Buffer.from(text)});
  await page.locator("input[name=consent]").check();
  await page.locator("input[name=allowTranslate]").check();
  await click(page,"上传至私有书库");
  await click(page,"逐章阅读");
  await click(page,"英译中");
  await page.getByRole("combobox",{name:"术语版本"}).selectOption({index:1});
  await click(page,"预估用量");
  await page.getByRole("checkbox",{name:/确认使用本机模型/}).check();
  await click(page,"开始翻译");
  await page.waitForURL("**/translations/*");
  await expect(page.getByText("已完成",{exact:true})).toBeVisible({timeout:200_000});
  await page.reload();
  const row=page.locator('[data-ordinal="0"]');
  await expect(row.getByRole("button",{name:"修订"})).toBeVisible();
  await fits(page);
  await expect(row).toContainText(/星际战士|提醒/);
  await page.setViewportSize({width:390,height:844});
  await fits(page);
  await row.getByRole("button",{name:"修订"}).click();
  const draft=row.getByRole("textbox",{name:"本段译稿"});
  const edit=await draft.inputValue()==="星际战士仰望要塞上空的星辰。"
    ?"星际战士在要塞上仰望群星。":"星际战士仰望要塞上空的星辰。";
  await draft.fill(edit);
  await click(page,"保存改译");
  await expect(row.getByRole("heading",{name:/修订 1/})).toBeVisible();
  await click(page,"锁定译文");
  await expect(page.getByRole("button",{name:"解除锁定"})).toBeVisible();
  await page.reload();
  await expect(row.getByText(edit,{exact:true})).toBeVisible();
  await page.evaluate(()=>window.scrollTo({top:0,behavior:"instant"}));
  await page.screenshot({path:testInfo.outputPath("translation-review-mobile.png"),fullPage:true});
  await page.setViewportSize({width:1280,height:840});
  await page.evaluate(()=>window.scrollTo({top:0,behavior:"instant"}));
  await page.screenshot({path:testInfo.outputPath("translation-review-desktop.png"),fullPage:true});
});
}
