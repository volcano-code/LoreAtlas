import test from 'node:test';
import assert from 'node:assert/strict';
import { recognize, normalizeLines, corrected, revisionId, readAsset } from '../src/lib/ocr-page.ts';
import {readFile} from 'node:fs/promises';
const signal=new AbortController().signal;
test('existing text takes priority and prevents OCR rendering', async()=>{
  const result=await recognize({hasText:true, render:()=>assert.fail()},'eng',signal);
  assert.deepEqual(result,[]);
});
test('normalized line geometry, confidence and revision identity stay bound to original page', async()=>{
  const blocks=normalizeLines([{text:'Horus Rising',bbox:{x0:10,y0:10,x1:90,y1:40},confidence:41}],100,200,'eng');
  assert.deepEqual(blocks[0].box,{x:.1,y:.05,width:.8,height:.15});
  assert.equal(blocks[0].review,true);
  const saved=corrected(blocks,['  HORUS RISING ']);
  assert.equal(blocks[0].text,'Horus Rising');
  assert.equal(saved[0].text,'HORUS RISING');
  assert.equal(saved[0].review,false);
  assert.notEqual(await revisionId('source',1,saved),await revisionId('source',2,saved));
  assert.notEqual(await revisionId('source',1,saved),await revisionId('source',1,blocks));
  assert.throws(()=>corrected(blocks,[' ']));
});
test('Chinese recognition joins Han character fragments but keeps book numbers and English spaces',()=>{
  const line={text:'荷 鲁 斯 崛 起 9787534188541 Horus Rising',bbox:{x0:2,y0:3,x1:82,y1:20},confidence:85};
  assert.equal(normalizeLines([line],100,30,'chi_sim')[0].text,'荷鲁斯崛起 9787534188541 Horus Rising');
});
test('cancellation before or during rendering never returns partial text', async()=>{
  const stop=new AbortController();
  const page={hasText:false,render:async()=>{stop.abort();return {}}};
  await assert.rejects(recognize(page,'chi_sim',stop.signal),{name:'AbortError'});
  await assert.rejects(recognize(page,'eng',AbortSignal.abort()),{name:'AbortError'});
});
test('offline installed languages and runtime are integrity checked without fetching',async()=>{
  for(const [asset,file] of [['eng','@tesseract.js-data/eng/4.0.0_best_int/eng.traineddata.gz'],
    ['chi_sim','@tesseract.js-data/chi_sim/4.0.0/chi_sim.traineddata.gz'],
    ['worker','tesseract.js/dist/worker.min.js'],['core','tesseract.js-core/tesseract-core-lstm.wasm.js']]){
    const buf=await readFile(new URL('../node_modules/'+file,import.meta.url));
    assert.equal((await readAsset(asset,signal,{match:async()=>new Response(buf)})).length,buf.length);
    await assert.rejects(readAsset(asset,signal,{match:async()=>new Response('bad'),delete:async()=>true}),/校验/);
  }
});
