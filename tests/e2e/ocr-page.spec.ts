import { expect, test } from "@playwright/test";
import { samplePdf, line } from "../../apps/web/tests/pdf-fixture.mjs";

test("local scan queue supports stopping, correction, offline reuse and text-layer exclusion", async ({page,context}) => {
  test.setTimeout(90000);
  await page.goto("/reader");
  const jpeg = await page.evaluate(() => {
    const c = document.createElement("canvas");
    c.width = 900; c.height = 500;
    const ctx = c.getContext("2d")!;
    ctx.fillStyle = "white"; ctx.fillRect(0,0,c.width,c.height);
    ctx.fillStyle = "black"; ctx.font = "bold 72px sans-serif";
    ctx.fillText("HORUS RISING",80,185);
    ctx.fillText("DAN ABNETT",80,310);
    return c.toDataURL("image/jpeg").split(",")[1];
  });
  const source = Buffer.from(jpeg,"base64").toString("hex");
  const scan = "q 900 0 0 500 0 0 cm BI /W 900 /H 500 /CS /RGB /BPC 8 /F [/AHx /DCT] ID " + source + "> EI Q";
  const buffer = samplePdf({size:"900 500",pages:[scan,line(40,220,"Native layer"),scan]});
  const leaks:string[] = [];
  page.on("request", req => {
    if (/^https?:/.test(req.url()) && (!req.url().startsWith(new URL(page.url()).origin + "/")
        || req.method() !== "GET" || /horus|abnett/i.test(req.url()))) leaks.push(req.method());
  });
  await page.locator("input[type=file]").setInputFiles({name:"30k-guide.pdf",mimeType:"application/pdf",buffer});
  const button = (name:string) => page.getByRole("button",{name,exact:true});
  const first = page.getByLabel("校正第 1 行");
  await page.getByLabel("识别语言").selectOption("eng");
  await button("开始识别").click();
  await button("停止识别").click();
  await expect(first).toHaveCount(0);
  await page.getByLabel("识别结束页").fill("2");
  await button("开始识别").click();
  await expect(first.or(page.getByRole("alert"))).toBeVisible({timeout:30000});
  await expect(first).toHaveValue(/HORUS RISING/i);
  await first.fill("荷鲁斯崛起");
  await button("确认校正").click();
  await button("文本重排").click();
  await expect(page.getByRole("article")).toContainText("荷鲁斯崛起");
  await page.getByRole("searchbox").fill("荷鲁斯崛起");
  await button("查找").click();
  await expect(page.getByText(/找到 1 条/)).toBeVisible();
  const download = page.waitForEvent("download");
  await button("下载本页 TXT").click();
  expect((await download).suggestedFilename()).toMatch(/^校正稿-1-[a-f0-9]{12}\.txt$/);
  await button("下一页").click();
  await expect(page.getByRole("article")).toContainText("Native layer");
  await expect(page.getByLabel("本机文字识别")).toHaveCount(0);
  await button("下一页").click();
  await context.setOffline(true);
  await page.getByLabel("识别语言").selectOption("eng");
  await button("开始识别").click();
  await expect(first).toHaveValue(/HORUS RISING/i,{timeout:20000});
  await context.setOffline(false);
  expect(leaks).toEqual([]);
});
