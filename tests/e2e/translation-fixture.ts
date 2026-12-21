import {expect, type Page} from "@playwright/test";

export const revisionId = "72184673-840b-4ad3-8720-bd51a5da1e74";
export const jobId = "d8047c64-2521-44fa-93d4-af5f6743642f";
export const expiresAt = () => new Date(Date.now() + 3600000).toISOString();
export const click = (p: Page, name: string) => p.getByRole("button",{name,exact:true}).click();

export async function enter(p: Page) {
  const user = {id:"test",username:"test",displayName:"测试账户"};
  await p.route("**/api/v1/auth/session",r=>r.fulfill({json:{user,csrfToken:"fixture",expiresAt:expiresAt()}}));
  await p.route("**/api/v1/me/shelf",r=>r.fulfill({json:{items:[],total:0}}));
  await p.route("**/api/v1/me/glossaries",r=>r.fulfill({json:{versions:[]}}));
  await p.route("**/api/v1/glossaries/*",r=>r.fulfill({json:{
    version:r.request().url().split("/").at(-1),terms:[
      {id:"horus-lupercal-30k",original:"Horus Lupercal",translation:"荷鲁斯",universe:"30k",aliases:["Horus"],sourceIds:[]}
    ],preferredIds:[]
  }}));
  await p.route("**/api/v1/sources",r=>r.fulfill({json:{items:[]}}));
}

export async function fits(p:Page) {
  expect(await p.evaluate(()=>document.documentElement.scrollWidth<=innerWidth)).toBeTruthy();
}

export const jobsPath="/api/v1/me/translations";
export const jobPath=jobsPath+"/"+jobId;
export const job={
  jobId,revisionId,scope:"chapter",provider:"ollama",model:"local-fixture",glossaryVersion:"warhammer-1",
  createdAt:"2026-12-20T10:00:00Z",status:"succeeded",version:2,completed:21,total:21,cacheHits:1,
  failedOrdinal:null,reason:null,parentJobId:null,canExport:true,
  usage:{inputTokens:64,outputTokens:28,cachedTokens:0,estimatedTokens:105,maxCost:"0",cost:"0",currency:"CNY"}
};
export const documentRow=()=>({
  uploadId:revisionId,revisionId,title:"合成星图阅读样本",format:"txt",sha256:"b".repeat(64),
  available:true,received:[0],workId:null,editionId:null,grantExpiresAt:expiresAt(),
  expiresAt:null,byteLength:80,partSize:1048576,evidenceRef:null,
});
export const segment=(ordinal:number)=>({
  ordinal,chapter:0,block:ordinal,source:"Test chart "+(ordinal+1),target:"星图 "+(ordinal+1),termIds:[],
  locked:false,reviewed:false,note:null as string|null,candidate:null as string|null,findings:[] as object[],
  editVersion:0,alignmentVersion:0,sourceIds:[ordinal],targetIds:[ordinal],
});

export async function jobFixture(p:Page) {
  await enter(p);
  const state={job:{...job}, rows:Array.from({length:21},(_,i)=>segment(i))};
  await p.route("**/api/v1/imports",r=>r.fulfill({json:{items:[documentRow()]}}));
  await p.route("**/api/v1/documents/*/chapters/0",r=>r.fulfill({json:{
    revisionId,index:0,total:3,format:"txt",title:"第一章 观测",privateCopy:true,expiresAt:expiresAt(),
    paragraphs:state.rows.map(row=>row.source),image:null
  }}));
  await p.route("**/api/v1/documents/*/permit",r=>r.fulfill({json:{privateCopy:true,expiresAt:expiresAt()}}));
  await p.route("**"+jobPath,r=>r.fulfill({json:state.job}));
  await p.route("**"+jobPath+"/segments?*",r=>{
    const params=new URL(r.request().url()).searchParams;
    const offset=Number(params.get("offset")),limit=Number(params.get("limit"));
    return r.fulfill({json:{offset,limit,items:state.rows.slice(offset,offset+limit),total:state.rows.length}});
  });
  return state;
}
