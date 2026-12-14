"""Loopback-only, explicit-asset server for actual browser inference evidence."""
import hashlib
import json
import mimetypes
import re
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

ROOT=Path(__file__).resolve().parents[3]
BASE=ROOT/'.local/vision-classifiers-v7'
WEB=Path(__file__).parent
RUNTIME=ROOT/'.local/vision-candidates-v1/runtime/ort'


def digest(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def main():
    selection_path=BASE/'training/run1/selection.json';selection=json.loads(selection_path.read_text())
    evaluation_path=BASE/'dataset/evaluation.json';evaluation=json.loads(evaluation_path.read_text())
    old=ROOT/'.local/vision-classifiers-v6/resume-2026-10-13/training/run2/export/v6-t0-eff1.onnx'
    files={'/':WEB/'index.html','/worker.mjs':WEB/'worker.mjs',
           '/legacy-common.mjs':ROOT/'experiments/web-vision-classifiers-v6/web/common.mjs',
           '/models/v6.onnx':old,'/models/v7.onnx':Path(selection['onnx']['path'])}
    for p in RUNTIME.iterdir():
        if p.is_file():files['/runtime/'+p.name]=p
    samples=[]
    for s in evaluation['samples']:
        url='/images/'+s['sampleId']+'.png';files[url]=Path(s['path'])
        samples.append({'sampleId':s['sampleId'],'url':url,'sha256':s['sha256'],'cohort':s['cohort']})
    source={str(p.relative_to(ROOT)):digest(p) for p in [WEB/'index.html',WEB/'worker.mjs',Path(__file__),files['/legacy-common.mjs'],selection_path,evaluation_path]}
    manifest={'models':[{'id':'v6','url':'/models/v6.onnx','sha256':digest(old),'axes':selection['axes'][:4],
                         'thresholds':dict.fromkeys(selection['axes'][:4],.5)},
                        {'id':'v7','url':'/models/v7.onnx','sha256':selection['onnx']['sha256'],'axes':selection['axes'],'thresholds':selection['thresholds']}],
              'samples':samples,'source':source}
    result_root=BASE/'web/results';result_root.mkdir(parents=True,exist_ok=True)
    class Handler(BaseHTTPRequestHandler):
        def reply_headers(self,status,kind,length):
            self.send_response(status);self.send_header('Content-Type',kind);self.send_header('Content-Length',str(length))
            self.send_header('Cross-Origin-Opener-Policy','same-origin');self.send_header('Cross-Origin-Embedder-Policy','require-corp')
            self.send_header('Cache-Control','no-store');self.end_headers()
        def do_GET(self):
            path=urlparse(self.path).path
            if path=='/manifest.json':body=json.dumps(manifest).encode();kind='application/json'
            elif path in files:
                body=files[path].read_bytes();kind='text/javascript' if path.endswith('.mjs') else mimetypes.guess_type(path)[0] or 'application/octet-stream'
                if path=='/':kind='text/html; charset=utf-8'
            else:self.send_error(404);return
            self.reply_headers(200,kind,len(body));self.wfile.write(body)
        def do_POST(self):
            length=int(self.headers.get('Content-Length','0'))
            if self.path!='/results' or not 0<length<20000000 or self.headers.get('Origin')!='http://127.0.0.1:3010':self.send_error(400);return
            try:
                data=json.loads(self.rfile.read(length));provider=data['provider']
                assert provider in ('wasm','webgpu') and data['experiment']=='v7-desk-resting' and data['source']==source
                assert all(digest(ROOT/k)==v for k,v in source.items())
                expected={(m['id'],s['sampleId']) for m in manifest['models'] for s in samples}
                assert len(data['rows'])==len(expected) and {(r['modelId'],r['sampleId']) for r in data['rows']}==expected
                path=result_root/f'{provider}.json'
                with path.open('x') as f:json.dump(data,f,ensure_ascii=False,indent=2)
                body=json.dumps({'saved':str(path),'rows':len(data['rows']),'provider':provider}).encode()
                self.reply_headers(200,'application/json',len(body));self.wfile.write(body)
            except Exception as e:self.send_error(400,str(e))
        def log_message(self,fmt,*args):
            if args and 'POST' in str(args[0]):super().log_message(fmt,*args)
    print('http://127.0.0.1:3010',flush=True)
    ThreadingHTTPServer(('127.0.0.1',3010),Handler).serve_forever()


if __name__=='__main__':main()
