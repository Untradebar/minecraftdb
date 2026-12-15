import threading
import unittest
import urllib.request
import urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from server import DemoHandler

class Upstream(BaseHTTPRequestHandler):
    seen=[]
    def log_message(self,*args): pass
    def do_GET(self):
        self.seen.append((self.path,self.headers.get('Authorization')))
        if self.path.endswith('/check'):
            self.send_response(302); self.send_header('Location','/secret'); self.end_headers(); return
        self.send_response(200); self.send_header('Content-Type','application/json'); self.end_headers()
        self.wfile.write(b'{"status":"ok"}')

class ProxyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.up=ThreadingHTTPServer(('127.0.0.1',0),Upstream)
        DemoHandler.upstream='http://127.0.0.1:'+str(cls.up.server_port)+'/api/v1'
        DemoHandler.api_key='dummy-test-key-not-a-real-credential'
        cls.proxy=ThreadingHTTPServer(('127.0.0.1',0),DemoHandler)
        for server in [cls.up,cls.proxy]: threading.Thread(target=server.serve_forever,daemon=True).start()
        cls.base='http://127.0.0.1:'+str(cls.proxy.server_port)
    @classmethod
    def tearDownClass(cls):
        for server in [cls.proxy,cls.up]: server.shutdown(); server.server_close()
    def req(self,path,method='GET',headers=None):
        try:
            r=urllib.request.urlopen(urllib.request.Request(self.base+path,method=method,headers=headers or {}),timeout=3)
        except urllib.error.HTTPError as e: r=e
        with r: return r.status,r.read(),r.headers
    def test_index_no_token(self):
        status,body,h=self.req('/')
        self.assertEqual(status,200); self.assertNotIn(DemoHandler.api_key.encode(),body)
        self.assertIn('default-src',h['Content-Security-Policy'])
    def test_proxy_auth(self):
        self.assertEqual(self.req('/api/health')[0],200)
        self.assertEqual(Upstream.seen[-1][1],'Bearer '+DemoHandler.api_key)
    def test_no_write_or_traversal(self):
        self.assertEqual(self.req('/api/tables/x','POST')[0],405)
        self.assertEqual(self.req('/api/../secret')[0],404)
        self.assertEqual(self.req('/api/tables/x/import')[0],404)
    def test_host_rebinding(self):
        self.assertEqual(self.req('/api/tables',headers={'Host':'evil.example'})[0],403)
    def test_redirect_not_forwarded(self):
        before=len(Upstream.seen)
        self.req('/api/check')
        self.assertEqual(len(Upstream.seen),before+1)
    def test_unreachable(self):
        old=DemoHandler.upstream
        try:
            DemoHandler.upstream='http://127.0.0.1:1'
            status,body,_=self.req('/api/health')
            self.assertEqual(status,502); self.assertIn(b'upstream_unavailable',body)
        finally: DemoHandler.upstream=old

if __name__=='__main__': unittest.main()
