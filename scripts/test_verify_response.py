"""Synthetic contract checks. No HTTP, database, account or credentials required."""
import copy
import json
import unittest
from unittest.mock import patch

from verify_response import check_payload, decode


def ok(data):
    return {"code":"00000","data":data}


class Acceptance(unittest.TestCase):
    def test_checkout_requires_a_new_committed_order(self):
        valid = {"queryToken":"x"*32,"orderNo":"ORD000000000000000000001","replayed":False,
                 "status":"STOCK_CONFIRMED","totalAmount":68}
        self.assertTrue(check_payload("checkout",ok(valid)))
        for patch in [{"queryToken":""},{"queryToken":True},{"orderNo":""},{"status":"PENDING_PAY"},{"replayed":True},
                      {"replayed":0},{"totalAmount":0},{"totalAmount":True}]:
            self.assertFalse(check_payload("checkout",ok({**valid,**patch})))
        for code in ("B2001","B2002","B2005"):
            self.assertFalse(check_payload("checkout",{"code":code,"data":valid}))

    def test_citations_are_validated_as_data(self):
        cite={"contentSha256":"a"*64,"docTitle":"fixture","version":1,"tenantId":"global","chunkText":"参考。不要摘取半句。","similarityScore":0.4}
        data={"mode":"generated","answer":"参考[依据1]","citations":[cite]}
        self.assertTrue(check_payload("qa",ok(data)))
        self.assertTrue(check_payload("generated",ok({**data,"answer":"参考。[依据1]"})))
        other = {**cite,"chunkText":"另一句","docTitle":"other"}
        self.assertTrue(check_payload("generated",ok({**data,"answer":"另一句[依据2]。参考[依据1]。","citations":[cite,other]})))
        for answer in ["摘取半句[依据1]", "参考[依据1]。无来源", "参考[依据1]。参考[依据1]", "[依据1]", "甲"*2401+"[依据1]"]:
            self.assertFalse(check_payload("qa",ok({**data,"answer":answer})))
        for update in [{"pageNumber":False}, {"pageNumber":0}, {"version":2**53},
                       {"validFrom":"2001-01-01"}, {"validUntil":"2100-01-01"},
                       {"validFrom":"2001-01-01","validUntil":"2002-01-01"},
                       {"validFrom":"2001-02-29","validUntil":"2100-01-01"}]:
            self.assertFalse(check_payload("qa",ok({**data,"citations":[{**cite,**update}]})))
        for change in [{"version":2},{"contentSha256":"b"*64}]:
            self.assertFalse(check_payload("qa",ok({**data,"citations":[cite,{**cite,**change}]})))
        self.assertTrue(check_payload("qa",ok({**data,"mode":"evidence_only"})))
        self.assertFalse(check_payload("generated",ok({**data,"mode":"evidence_only"})))
        for patch in ({"mode":"refused"},{"citations":[]},{"citations":None},
                      {"citations":[{**cite,"contentSha256":"x"}]},{"citations":[{}]},{"citations":[{**cite,"version":True}]},
                      {"citations":[{**cite,"tenantId":"other"}]},
                      {"answer":"[依据2]"},{"answer":"无标记"},{"answer":"[依据1]和[依据X]"}):
            self.assertFalse(check_payload("qa",ok({**data,**patch})))
        self.assertFalse(check_payload("qa",ok({"answer":"contains citations as text"})))

    @patch.dict("os.environ", {"TENANT_ID": "fixture"}, clear=True)
    def test_each_product_checks_its_own_stock(self):
        rows=[{"skuCode":f"SKU{n}","id":n,"tenantId":"fixture","price":68,
               "status":"ON_SALE","stock":3,"version":0,"spuName":"合成商品"} for n in (1001,1002,1003)]
        self.assertTrue(check_payload("products",ok(rows)))
        for value in [0,None,False,-1]:
            bad=copy.deepcopy(rows)
            bad[1]["stock"]=value
            self.assertFalse(check_payload("products",ok(bad)))
        self.assertFalse(check_payload("products",ok(rows[1:]+rows[1:2])))
        for bad in [{"tenantId":"other"},{"tenantId":None},{"price":68.01},{"price":False},{"id":1002},{"id":"1001"}]:
            self.assertFalse(check_payload("products",ok([{**rows[0],**bad},*rows[1:]])))
        self.assertTrue(check_payload("products",ok([rows[0],{**rows[1],"tenantId":"global"},rows[2]])))

        for field in ("version", "spuName"):
            altered = copy.deepcopy(rows)
            del altered[2][field]
            self.assertFalse(check_payload("products",ok(altered)), field)
        for change in ({"version":False}, {"version":-1}, {"version":2**53}, {"stock":2**53},
                       {"price":0.001}, {"price":0.013}, {"spuName":"  "}, {"unit":False},
                       {"stockAlert":-5}, {"category":[]}, {"detail":{}}):
            altered = copy.deepcopy(rows)
            altered[2].update(change)
            self.assertFalse(check_payload("products",ok(altered)), str(change))
        self.assertFalse(check_payload("products",ok([{**rows[0],"tenantId":"global"},*rows[1:]])))
        self.assertTrue(check_payload("products",ok([*rows[:2],{**rows[2],"price":0.29,"stockAlert":0}])))

    def test_marketing_requires_persistence_and_review_state(self):
        record={"taskId":1,"copies":[{"channel":"MOMENTS","title":"test","content":"draft","call_to_action":"check"}],
                "mode":"model","replayed":False,"templateStages":[],
                "review_status":"PENDING_HUMAN_REVIEW","compliance":{"passed":True}}
        self.assertTrue(check_payload("marketing",ok(record)))
        for patch in ({"taskId":None},{"copies":[]},{"review_status":"APPROVED"},{"mode":"legacy"},
                      {"replayed":True},{"replayed":"true"},{"templateStages":["MOMENTS"]},{"mode":"mixed"},{"mode":"template"},
                      {"copies":[{**record["copies"][0],"call_to_action":""}]}):
            self.assertFalse(check_payload("marketing",ok({**record,**patch})))

    def test_healthy_requires_the_expected_database_for_each_upstream(self):
        java = ok({"status":"UP","db":"UP"})
        ai = ok({"status":"ok","database":"connected"})
        self.assertTrue(check_payload("backend-health",java))
        self.assertTrue(check_payload("ai-health",ai))
        for payload in [ok({}),ok(None),ok({"status":"ok","database":"unavailable"}),ok({"status":"UP","db":"DOWN"})]:
            self.assertFalse(check_payload("backend-health",payload))
            self.assertFalse(check_payload("ai-health",payload))
        self.assertFalse(check_payload("backend-health",ai))
        self.assertFalse(check_payload("ai-health",java))

    def test_invalid_json_and_unknown_payloads_fail_closed(self):
        for text in ('{','null','{"code":"bad","code":"00000"}','[]','{"x":NaN}'):
            self.assertEqual(decode(text),{})
        for op in ('qa','products','checkout','generated','marketing'):
            for value in [None,False,[],{"data":1},ok("bad"),ok([None])]:
                self.assertFalse(check_payload(op,value))
        self.assertEqual(decode(json.dumps(ok(None))),ok(None))


if __name__ == "__main__":
    unittest.main()
