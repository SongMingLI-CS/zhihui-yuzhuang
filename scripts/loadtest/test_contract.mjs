import assert from 'node:assert/strict';
import { classify, assess, checkFixture } from './contract.mjs';

const ok = {code:'00000',data:{orderNo:'ORD0001',queryToken:'x'.repeat(32),replayed:false,status:'STOCK_CONFIRMED',totalAmount:68}};
assert.equal(classify(200, ok, 68), 'created');
assert.equal(classify(200, {...ok,data:{...ok.data,replayed:true}},68,'ORD0001'),'replay');
assert.equal(classify(200, {...ok,data:{...ok.data,replayed:true}},68,'ORD0002'),'invalid');
assert.equal(classify(200,{...ok,data:{...ok.data,queryToken:null}},68),'invalid');
assert.equal(classify(200,{...ok,data:{...ok.data,queryToken:'x'}},68),'invalid');
assert.equal(classify(200, ok, 67),'invalid');
assert.equal(classify(200, {...ok,data:{...ok.data,orderNo:''}},68),'invalid');
assert.equal(classify(409,{code:'B2001'},68),'soldOut');
assert.equal(classify(409,{code:'B2002'},68),'invalid');
assert.equal(classify(409,{code:'B2005'},68),'invalid');
assert.equal(classify(200, null, 68),'invalid');
assert.equal(checkFixture({code:'00000',data:{id:1,price:68,stock:9,status:'ON_SALE'}},1,68,9),true);
assert.equal(checkFixture({code:'00000',data:{id:1,price:68,stock:0,status:'ON_SALE'}},1,68,9),false);
const counts={created:8,soldOut:19,invalid:0,replayed:20,attempts:27,fixture:1,empty:1,p95:12.2};
assert.equal(assess(counts,9).ok,true);
for(const change of [{created:0,soldOut:27},{created:9},{invalid:1},{replayed:0},{attempts:0},{fixture:0},{empty:0},{p95:null},{p95:NaN}]){
  assert.equal(assess({...counts,...change},9).ok,false);
}
console.log('23 offline checkout checks passed');
