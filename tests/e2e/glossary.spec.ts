import {test,expect} from "@playwright/test";

test("glossary links the two Death Guard contexts to distinct evidence",async({page})=>{
  await page.goto("/works/horus-rising");
  await page.getByRole("link",{name:"查阅战锤术语"}).click();
  const search=page.getByRole("searchbox",{name:"查找术语"});
  await search.fill("卢佩卡尔");
  await expect(page.getByRole("heading",{name:"荷鲁斯",exact:true})).toBeVisible();
  await search.fill("Death Guard");
  const graph=page.getByRole("link",{name:"查看书目图谱"});
  await expect(graph).toHaveAttribute("href",/death-guard&category=30k/);
  await page.getByRole("button",{name:"战锤 40,000"}).click();
  await expect(graph).toHaveAttribute("href",/death-guard&category=40k/);
  await expect(page.locator("article a[href^='https://']").first()).toBeVisible();
  await page.setViewportSize({width:320,height:780});
  expect(await page.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBeTruthy();
  await search.fill("Horus");
  await expect(page.getByText("当前范围内未找到术语。")).toBeVisible();
  await page.getByRole("button",{name:"清除筛选"}).click();
  await expect(page.getByText("26 条记录")).toBeVisible();
});
