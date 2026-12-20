import assert from 'node:assert/strict';
import { classify, assess, checkFixture } from './contract.mjs';

const ok = {code:'00000',data:{orderNo:'ORD000000000000000000001',queryToken:'x'.repeat(32),replayed:false,status:'STOCK_CONFIRMED',totalAmount:68}};
assert.equal(classify(200, ok, 68), 'created');
assert.equal(classify(200, {...ok,data:{...ok.data,replayed:true}},68,'ORD000000000000000000001'),'replay');
assert.equal(classify(200, {...ok,data:{...ok.data,replayed:true}},68,'ORD0002'),'invalid');
assert.equal(classify(200,{...ok,data:{...ok.data,queryToken:null}},68),'invalid');
assert.equal(classify(200,{...ok,data:{...ok.data,queryToken:'x'}},68),'invalid');
assert.equal(classify(200, ok, 67),'invalid');
assert.equal(classify(200, {...ok,data:{...ok.data,orderNo:''}},68),'invalid');
assert.equal(classify(409,{code:'B2001'},68),'soldOut');
assert.equal(classify(409,{code:'B2002'},68),'invalid');
assert.equal(classify(409,{code:'B2005'},68),'invalid');
assert.equal(classify(200, null, 68),'invalid');
const fixture = {code:'00000',data:{id:1,tenantId:'one',price:68,stock:9,status:'ON_SALE'}};
assert.equal(checkFixture(fixture,1,68,9,'one'),true);
assert.equal(checkFixture(fixture,1,68,9,'other'),false);
assert.equal(checkFixture({...fixture,data:{...fixture.data,tenantId:undefined}},1,68,9,'one'),false);
assert.equal(checkFixture({...fixture,data:{...fixture.data,tenantId:'global'}},1,68,9,'one'),false);
assert.equal(classify(200,{...ok,data:{...ok.data,orderNo:'unconfirmed'}},68),'invalid');
assert.equal(checkFixture({code:'00000',data:{id:1,tenantId:'one',price:68,stock:0,status:'ON_SALE'}},1,68,9,'one'),false);
const counts={created:8,soldOut:19,invalid:0,replayed:20,attempts:27,fixture:1,empty:1,p95:12.2};
assert.equal(assess(counts,9).ok,true);
for(const change of [{created:0,soldOut:27},{created:9},{invalid:1},{replayed:0},{attempts:0},{fixture:0},{empty:0},{p95:null},{p95:NaN}]){
  assert.equal(assess({...counts,...change},9).ok,false);
}
console.log('Offline checkout checks passed');
