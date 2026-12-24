"""Static gate for the checked-in flat Nginx templates. This does not run Nginx or contact a service."""
from __future__ import annotations

import json
from pathlib import Path
import re
import sys
import unittest

ROOT = Path(__file__).resolve().parents[1]
NGINX = ROOT / "deploy" / "nginx"
UPSTREAMS = {"api":"backend:8080","ai":"ai-service:8000","b":"web:3000","h5":"h5:80"}


def read(file):
    return file.read_text(encoding="utf-8-sig")


def render(prod):
    # Supply synthetic placeholders only. Keep native Nginx variables intact.
    name = "nginx.prod.conf.template" if prod else "nginx.conf"
    template = read(NGINX / name)
    template = re.sub(r"(?m)^\s*#.*$", "", template)
    template = re.sub(r"\$\{([A-Z_]+)\}", lambda m: "fixture.invalid" if m[1]=="SERVER_NAME"
                      else "/fixture/placeholder",template)
    template = template.replace("include /etc/nginx/conf.d/proxy-common.inc;", read(NGINX/"proxy-common.inc"))
    if "include /" in template or re.search(r"\$\{[A-Z_]+\}", template):
        raise ValueError("template contract changed")
    # Only the TLS virtual host proxies in the production template.
    if prod:
        template = template[template.index("listen 443 ssl;"):]
    blocks = re.findall(r"(?ms)^\s*location\s+([^\n{}]+?)\s*\{(.*?)^\s*\}", template)
    if len(blocks) != len(re.findall(r"(?m)^\s*location\s+",template)):
        raise ValueError("unsupported location")
    return blocks


def resolve(blocks, path):
    exact = [body for spec,body in blocks if spec == "= "+path]
    expressions = [body for spec,body in blocks if spec.startswith("~ ") and re.search(spec[2:],path)]
    prefixes = [(len(spec),body) for spec,body in blocks if spec.startswith("/") and path.startswith(spec)]
    if len(exact)>1 or not prefixes:
        raise ValueError("missing or ambiguous route")
    return (exact or expressions or [max(prefixes)[1]])[0]


def destinations():
    # These are the paths in our OpenAPI file. A separate contract test checks YAML and references.
    paths = re.findall(r"(?m)^  (/[^:\s]+):\s*$",read(ROOT/"docs/api-spec.yaml"))
    if not paths or len(paths)!=len(set(paths)):
        raise ValueError("empty or duplicate paths")
    return [re.sub(r"\{[^}]+\}", "123", path) for path in paths]+["/b/","/h5/","/h5/assets/sample.js"]


def check_routes():
    report = []
    for prod in (False,True):
        blocks = render(prod)
        for path in destinations():
            app = path.split("/")[1]
            body = resolve(blocks,path)
            dest = re.search(r"set\s+(\$\w+)\s+http://([^;\s]+);",body)
            if not dest or dest[2]!=UPSTREAMS[app] or f"proxy_pass {dest[1]};" not in body:
                raise ValueError(f"unexpected upstream {prod} {path}")
            if "proxy_set_header X-Request-Id $yz_trace;" not in body or "proxy_http_version 1.1;" not in body:
                raise ValueError(f"missing proxy contract {path}")
            size = re.search(r"client_max_body_size (\w+);",body)
            report.append(dict(template="tls" if prod else "development",path=path,upstream=dest[2],
                               limit=size[1] if size else "inherit",bufferingOff="proxy_buffering off;" in body))
    return report


class Gateway(unittest.TestCase):
    def test_routes(self):
        self.assertEqual(len(check_routes()), 2*len(destinations()))

    def test_portal(self):
        # Keep both links available without requiring the other application to be up.
        pages = [resolve(render(prod), "/").strip() for prod in (False, True)]
        self.assertEqual(pages[0], pages[1])
        self.assertIn("return 200", pages[0])
        self.assertEqual(re.findall(r'<a href="([^"]+)"', pages[0]), ["/h5/", "/b/"])
        self.assertNotIn("proxy_pass", pages[0])
        self.assertIn('href="/h5/portal.css"', pages[0])
        for asset in ("portal.css", "fields.svg", "favicon.svg"):
            self.assertTrue((ROOT / "h5" / "public" / asset).is_file())

    def test_stream_and_upload(self):
        for prod in (False,True):
            blocks=render(prod)
            stream=resolve(blocks,"/api/v1/events/stream")
            for item in ("proxy_buffering off;","proxy_cache off;","gzip off;","proxy_read_timeout 60s;"):
                self.assertIn(item, stream)
            upload=resolve(blocks,"/ai/v1/knowledge/docs/upload")
            self.assertIn("client_max_body_size 6m;",upload)
            self.assertIn("proxy_read_timeout 300s;",upload)
            if prod:
                self.assertIn("limit_req zone=rl_upload",upload)
                self.assertIn("client_max_body_size 1m;",resolve(blocks,"/ai/v1/qa/ask"))
                self.assertIn("client_max_body_size 256k;",resolve(blocks,"/api/v1/orders/checkout"))
                self.assertIn("client_max_body_size 64k;",resolve(blocks,"/api/v1/auth/login"))
                # There is no merchant media controller. Never grant a larger body budget for it.
                self.assertNotIn("12m;",resolve(blocks,"/api/v1/merchant/media/item"))

    def test_access_format(self):
        for file in ("nginx.prod.conf.template","nginx.conf"):
            raw = read(NGINX/file)
            fmt = re.search(r"log_format yz_safe ([^;]+);",raw)[1]
            self.assertEqual(set(re.findall(r"\$\w+",fmt)),{
                "$yz_trace","$request_method","$status","$request_time","$body_bytes_sent","$upstream_status"})
            self.assertIn('~^[A-Za-z0-9._-]{1,64}$',raw)
            self.assertIn("default $request_id;",raw)
        self.assertIn("access_log off;",read(ROOT/"h5/nginx.conf"))

    def test_response_trace_for_gateway_and_proxied_requests(self):
        # add_header without "always" omits gateway-generated errors. A child
        # add_header shadows the entire list inherited from the server.
        for name, expected in [("nginx.conf", 1), ("nginx.prod.conf.template", 2)]:
            text = re.sub(r"(?m)^\s*#.*$", "", read(NGINX/name))
            text = text.replace("include /etc/nginx/conf.d/proxy-common.inc;", read(NGINX/"proxy-common.inc"))
            servers = re.split(r"(?m)^server\s*\{", text)[1:]
            self.assertEqual(len(servers), expected)
            for server in servers:
                prefix, rest = re.split(r"(?m)^    location\s", server, maxsplit=1)
                self.assertEqual(re.findall(r"(?im)^\s*add_header\s+X-Request-Id\s+([^;]+);", prefix),
                                 ["$yz_trace always"])
                self.assertNotRegex(rest, r"(?m)^\s*(?:add_header|proxy_pass_header|proxy_hide_header)\s")
                if "proxy_pass " in rest:
                    self.assertEqual(prefix.count("proxy_hide_header X-Request-Id;"), 1)
                    self.assertNotIn("proxy_intercept_errors on;", server)
        tls = read(NGINX/"nginx.prod.conf.template").split("listen 443 ssl;", 1)[1].split("    location", 1)[0]
        for directive in ("limit_req_status 429;", "limit_conn_status 429;"):
            self.assertIn(directive, tls)

    def test_static_shell(self):
        h5=read(ROOT/"h5/nginx.conf")
        self.assertIn("try_files $uri =404;",h5)
        self.assertIn("try_files $uri $uri/ /h5/index.html;",h5)
        self.assertIn("runtimeCaching: []",read(ROOT/"h5/vite.config.ts"))


if __name__=="__main__":
    if sys.argv[1:]==["--report"]:
        print(json.dumps({"scope":"static, no running proxy","routes":check_routes()},indent=2))
    else:
        unittest.main()
