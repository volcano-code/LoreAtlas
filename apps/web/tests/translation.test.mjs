import assert from "node:assert/strict";
import test from "node:test";
import { mapAnchor, ranges, mergeIds } from "../src/lib/alignment.ts";
import { exportTerms } from "../src/lib/glossary-csv.ts";

test("isolate alignment versions, retain ordinal anchors across merges, and mark missing targets",()=>{
  const pair={sourceIds:[9,10,11],targetIds:[9],alignmentVersion:2};
  assert.deepEqual(mapAnchor(10,2,"source",[pair]),[9]);
  assert.deepEqual(mapAnchor(9,2,"target",[pair]),[9,10,11]);
  assert.equal(mapAnchor(10,1,"source",[pair]),null);
  assert.equal(mapAnchor(10,2,"target",[pair]),null);
  assert.equal(mapAnchor(11,2,"source",[{...pair,targetIds:[]}]),null);
  assert.deepEqual(mapAnchor(4,0,"source",[{sourceIds:[4],targetIds:[4,5],alignmentVersion:0}]),[4,5]);
  assert.equal(mapAnchor(4,0,"source",[{sourceIds:[4],targetIds:[4,6],alignmentVersion:0}]),null);
  assert.deepEqual(mergeIds(9,11),[9,10,11]);
  assert.throws(()=>mergeIds(12,9));
  assert.throws(()=>mergeIds(0,32));
  assert.equal(ranges([0,1,4,8,9,10]), "1–2、5、9–11");
});

test("personal glossary CSV quotes embedded punctuation and neutralizes spreadsheet expressions",()=>{
  assert.equal(exportTerms([{original:'Horus, "the test"',translation:"示例",universe:"30k"},
      {original:"   @calc",translation:"=formula",universe:null}]),
    '\ufefforiginal,translation,universe\r\n"Horus, ""the test""","示例","30k"\r\n"\'   @calc","\'=formula",""\r\n');
});
