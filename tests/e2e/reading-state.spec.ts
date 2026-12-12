import { expect, test, type Page } from "@playwright/test";
import { randomBytes,createHash } from "node:crypto";

test.use({trace:"off",screenshot:"off",video:"off"});
test.skip(process.env.LOREATLAS_LICENSED_IMPORT_E2E !== "1", "Needs the disposable verification stack and document key.");
const click = (p:Page,name:string) => p.getByRole("button",{name,exact:true}).click();
const guide = Buffer.from("第一章 开篇\nHorus Rising · Dan Abnett\n第二章 接读\nFalse Gods · Graham McNeill");
const choose = (p:Page,name:string,buffer=guide) => p.locator("input[type=file]").setInputFiles({name,buffer,mimeType:"text/plain"});

test("Warhammer edition prefill and concurrent private notes on two devices",async ({page,browser,baseURL}) => {
  const second = await browser.newPage({baseURL,viewport:{width:390,height:844}});
  const headers = {Origin:new URL(baseURL!).origin};
  const data = {username:"read_"+randomBytes(7).toString("hex"),password:randomBytes(24).toString("hex")};
  try {
    expect((await page.request.post("/api/v1/auth/register",{headers,data})).status()).toBe(201);
    expect((await second.request.post("/api/v1/auth/login",{headers,data})).ok()).toBe(true);
    await page.goto("/works/horus-rising");
    await page.locator(".edition-card").filter({hasText:"9787534188541"}).getByRole("link",{name:"导入我的原件"}).click();
    await expect(page.getByLabel("版次编号")).toHaveValue("horus-rising-zh-9787534188541");
    await expect(page.getByLabel("书名")).toHaveValue(/荷鲁斯崛起/);
    // The guide is an independent document, not an edition of the novel.
    await page.goto("/library");
    await page.getByLabel("书名").fill("荷鲁斯之乱书目卡");
    await choose(page,"30k.txt");
    await page.getByRole("checkbox",{name:/我有权上传/}).check();
    await click(page,"上传至私有书库");
    await click(page,"打开阅读");
    await click(page,"启用笔记与同步");
    await expect(page.getByText(/云端版本 0/)).toBeVisible();
    await second.goto("/library");
    await click(second,"打开阅读");
    await click(second,"启用笔记与同步");
    await expect(second.getByText(/云端版本 0/)).toBeVisible();
    await click(page,"下一页");
    await click(page,"添加书签");
    await page.getByLabel("当前位置笔记").fill("第二册核对伪神");
    await click(page,"保存笔记与进度");
    await expect(page.getByText(/云端版本 1/)).toBeVisible();
    await click(second,"保存进度与书签");
    await click(second,"使用云端版本");
    await expect(second.getByRole("article")).toContainText("False Gods");
    await expect(second.getByRole("button",{name:"移除书签"})).toBeVisible();
    await click(second,"修改");
    await second.getByLabel("修改原位置笔记").fill("核对已完成");
    await click(second,"保存笔记与进度");
    await expect(second.getByText(/云端版本 2/)).toBeVisible();
    await click(page,"上一页");
    await click(page,"保存进度与书签");
    await click(page,"保留本机位置");
    await expect(page.getByText(/云端版本 3/)).toBeVisible();
    await expect(page.getByRole("article")).toContainText("Horus Rising");
    await click(page,"核对已完成");
    await expect(page.getByRole("article")).toContainText("False Gods");
    page.once("dialog",d => d.accept());
    await click(page,"删除笔记");
    await expect(page.getByText(/云端版本 4/)).toBeVisible();
    await second.reload();
    await click(second,"打开阅读");
    await click(second,"启用笔记与同步");
    await expect(second.getByText(/云端版本 4/)).toBeVisible();
    await expect(second.getByText("核对已完成")).toHaveCount(0);
    expect(await second.evaluate(()=>document.documentElement.scrollWidth<=innerWidth+1)).toBe(true);
    for (const p of [page,second]) expect(await p.evaluate(()=>JSON.stringify([localStorage,sessionStorage]))).not.toMatch(/核对|书目卡/);
  } finally { await second.close(); }
});

test("position-only links match across renames and never send book or annotations",async ({page,browser,baseURL}) => {
  const second = await browser.newPage({baseURL});
  const headers = {Origin:new URL(baseURL!).origin};
  const data = {username:"ref_"+randomBytes(7).toString("hex"),password:randomBytes(24).toString("hex")};
  const bodies:string[] = [];
  const open = async (p:Page,name:string,buffer=guide) => {
    await p.goto("/reader");
    await choose(p,name,buffer);
    await click(p,"启用位置同步");
  };
  try {
    expect((await page.request.post("/api/v1/auth/register",{headers,data})).status()).toBe(201);
    expect((await second.request.post("/api/v1/auth/login",{headers,data})).ok()).toBe(true);
    for (const p of [page,second]) p.on("request",r=>{if(r.postData()) bodies.push(r.postData()!);});
    await open(page,"original.txt");
    await expect(page.getByText(/云端版本 0/)).toBeVisible();
    await click(page,"下一页");
    await click(page,"添加书签");
    await click(page,"保存进度");
    await expect(page.getByText(/云端版本 1/)).toBeVisible();
    await open(second,"renamed.txt");
    await expect(second.getByRole("article")).toContainText("False Gods");
    await expect(second.getByRole("button",{name:"添加书签"})).toBeVisible();
    await open(second,"original.txt",Buffer.concat([guide,Buffer.from("\nOther")]));
    await expect(second.getByText(/云端版本 0/)).toBeVisible();
    page.once("dialog",d=>d.accept());
    await click(page,"清除云端位置");
    await click(page,"启用位置同步");
    await expect(page.getByText(/云端版本 0/)).toBeVisible();
    expect(bodies.join("")).not.toMatch(/original|renamed|Horus|False Gods|bookmark/);
    expect(bodies.join("")).not.toContain(createHash("sha256").update(guide).digest("hex"));
  } finally { await second.close(); }
});
