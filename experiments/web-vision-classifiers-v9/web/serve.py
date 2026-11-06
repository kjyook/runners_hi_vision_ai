"""Explicit loopback assets for a real browser run, with source/hash binding."""
import hashlib
import json
import mimetypes
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

ROOT=Path(__file__).resolve().parents[3];BASE=ROOT/'.local/vision-classifiers-v9';WEB=Path(__file__).parent
def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()
def read(path):return json.loads(Path(path).read_text())

def main():
    selection_path=BASE/'training/run1/selection.json';selection=read(selection_path)
    evaluation_path=BASE/'dataset/evaluation.json';evaluation=read(evaluation_path)
    assert sha(selection['onnx']['path'])==selection['onnx']['sha256']
    files={'/':WEB/'index.html','/worker.mjs':WEB/'worker.mjs','/decisions.mjs':WEB/'decisions.mjs',
           '/legacy-common.mjs':ROOT/'experiments/web-vision-classifiers-v6/web/common.mjs',
           '/model.onnx':Path(selection['onnx']['path']),'/legacy-decisions.mjs':ROOT/'experiments/web-vision-classifiers-v8/web/decisions.mjs'}
    for path in (ROOT/'.local/vision-candidates-v1/runtime/ort').iterdir():
        if path.is_file():files['/runtime/'+path.name]=path
    samples=[]
    for s in evaluation['samples']:
        url='/images/'+s['sampleId']+'.png';files[url]=Path(s['path'])
        samples.append({'sampleId':s['sampleId'],'url':url,'sha256':s['sha256']})
    pinned=[WEB/'index.html',WEB/'worker.mjs',WEB/'decisions.mjs',Path(__file__),files['/legacy-common.mjs'],selection_path,evaluation_path,files['/model.onnx']]
    v8_path=ROOT/'.local/vision-classifiers-v8/training/run1/selection.json';v8=read(v8_path)
    pinned.extend([v8_path,files['/legacy-decisions.mjs']])
    source={str(p.relative_to(ROOT)):sha(p) for p in pinned}
    manifest={'model':{'url':'/model.onnx','sha256':selection['onnx']['sha256']},'gateThresholds':selection['gateThresholds'],'samples':samples,'source':source,'v8GateThresholds':v8['gateThresholds']}
    result_dir=BASE/'web/results';result_dir.mkdir(parents=True,exist_ok=True)
    class Handler(BaseHTTPRequestHandler):
        def send_body(self,body,kind):
            self.send_response(200);self.send_header('Content-Type',kind);self.send_header('Content-Length',str(len(body)))
            self.send_header('Cross-Origin-Opener-Policy','same-origin');self.send_header('Cross-Origin-Embedder-Policy','require-corp');self.send_header('Cache-Control','no-store');self.end_headers();self.wfile.write(body)
        def do_GET(self):
            path=urlparse(self.path).path
            if path=='/manifest.json':return self.send_body(json.dumps(manifest).encode(),'application/json')
            if path not in files:return self.send_error(404)
            kind='text/javascript' if path.endswith('.mjs') else 'text/html; charset=utf-8' if path=='/' else mimetypes.guess_type(path)[0] or 'application/octet-stream'
            self.send_body(files[path].read_bytes(),kind)
        def do_POST(self):
            length=int(self.headers.get('Content-Length','0'))
            if self.path!='/results' or self.headers.get('Origin')!='http://127.0.0.1:3012' or not 0<length<20000000:return self.send_error(400)
            try:
                data=json.loads(self.rfile.read(length));provider=data['provider']
                assert provider in ('wasm','webgpu') and data['experiment']=='v9-full-visibility'
                assert data['source']==source and data['modelSha256']==selection['onnx']['sha256']
                assert all(sha(ROOT/k)==v for k,v in source.items())
                assert len(data['rows'])==len(samples) and {r['sampleId'] for r in data['rows']}=={s['sampleId'] for s in samples}
                path=result_dir/f'{provider}.json'
                with path.open('x') as f:json.dump(data,f,ensure_ascii=False,indent=2)
                self.send_body(json.dumps({'saved':str(path),'photos':len(samples),'imageInferences':len(samples)*2,'provider':provider}).encode(),'application/json')
            except Exception as error:self.send_error(400,str(error))
        def log_message(self,fmt,*args):
            if args and ('POST' in str(args[0]) or '404' in str(args)):super().log_message(fmt,*args)
    print('http://127.0.0.1:3012',flush=True);ThreadingHTTPServer(('127.0.0.1',3012),Handler).serve_forever()

if __name__=='__main__':main()
