"""Loopback-only allowlisted verification assets and source-bound results."""
import hashlib,json,mimetypes
from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse
ROOT=Path(__file__).resolve().parents[3];BASE=ROOT/'.local/vision-classifiers-v15';WEB=Path(__file__).parent
def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()
def read(p):return json.loads(Path(p).read_text())

def main():
 sp=BASE/'training/run1/selection.json';selection=read(sp);ep=BASE/'dataset/evaluation.json';samples=read(ep)['samples']
 assert sha(selection['onnx']['path'])==selection['onnx']['sha256']
 files={'/':WEB/'index.html','/worker.mjs':WEB/'worker.mjs','/decisions.mjs':WEB/'decisions.mjs','/web-vision-classifiers-v11/web/decisions.mjs':ROOT/'experiments/web-vision-classifiers-v11/web/decisions.mjs','/web-vision-classifiers-v12/web/decisions.mjs':ROOT/'experiments/web-vision-classifiers-v12/web/decisions.mjs','/model.onnx':Path(selection['onnx']['path']),
  '/legacy-common.mjs':ROOT/'experiments/web-vision-classifiers-v6/web/common.mjs','/legacy-decisions.mjs':ROOT/'experiments/web-vision-classifiers-v8/web/decisions.mjs'}
 for p in (ROOT/'.local/vision-candidates-v1/runtime/ort').iterdir():
  if p.is_file():files['/runtime/'+p.name]=p
 public=[]
 for s in samples:
  url='/images/'+s['sampleId']+'.png';files[url]=Path(s['path']);public.append({'sampleId':s['sampleId'],'sha256':s['sha256'],'url':url})
 p10=ROOT/'.local/vision-classifiers-v10/training/run1/selection.json';p9=ROOT/'.local/vision-classifiers-v9/training/run1/selection.json'
 p11=ROOT/'.local/vision-classifiers-v11/training/run1/selection.json'
 p12=ROOT/'.local/vision-classifiers-v12/training/run1/selection.json'
 p13=ROOT/'.local/vision-classifiers-v13/training/run1/selection.json'
 files['/web-vision-classifiers-v13/web/decisions.mjs']=ROOT/'experiments/web-vision-classifiers-v13/web/decisions.mjs'
 p14=ROOT/'.local/vision-classifiers-v14/training/run1/selection.json'
 files['/web-vision-classifiers-v14/web/decisions.mjs']=ROOT/'experiments/web-vision-classifiers-v14/web/decisions.mjs'
 v14=read(p14)
 pinned=[p14,files['/web-vision-classifiers-v14/web/decisions.mjs'],p13,files['/web-vision-classifiers-v13/web/decisions.mjs'],p12,files['/web-vision-classifiers-v12/web/decisions.mjs'],p11,files['/web-vision-classifiers-v11/web/decisions.mjs'],WEB/'index.html',WEB/'worker.mjs',WEB/'decisions.mjs',Path(__file__),files['/legacy-common.mjs'],files['/legacy-decisions.mjs'],files['/model.onnx'],sp,ep,p10,p9]
 source={str(p.relative_to(ROOT)):sha(p) for p in pinned};prior=read(p10)
 v11=read(p11)
 v12=read(p12)
 config={'gate':{a:{k:v[k] for k in ('candidate','mode','threshold')} for a,v in v14['gate'].items()},'prior':{'desk':{'alpha':v12['desk']['alpha']},'gate':{a:{'mode':v['mode'],'threshold':v['threshold']} for a,v in v12['gate'].items()},
  'prior':{'behavior':{a:{'alpha':v['alpha']} for a,v in v11['behavior'].items()},'gate':{a:{'mode':v['mode'],'threshold':v['threshold']} for a,v in v11['gate'].items()},
   'v10':{'behaviorAlpha':prior['behaviorAlpha'],'reader':{k:prior['reader'][k] for k in ('low','high')},'gateThresholds':prior['gateThresholds']},'v9GateThresholds':read(p9)['gateThresholds']}}}

 v13=read(p13);config['prior']={'gate':{a:{k:v[k] for k in ('candidate','mode','threshold')} for a,v in v13['gate'].items()},'prior':config['prior']}
 config={'phone':{k:selection['phone'][k] for k in ('mode','threshold')},'reading':{'alpha':selection['reading']['alpha']},'readingBaseAlpha':v11['behavior']['reading_or_writing']['alpha'],'prior':config}
 manifest={'model':{'url':'/model.onnx','sha256':selection['onnx']['sha256']},'config':config,'source':source,'samples':public}
 result_dir=BASE/'web/results';result_dir.mkdir(parents=True,exist_ok=True)
 class Handler(BaseHTTPRequestHandler):
  def body(self,body,kind):
   self.send_response(200);self.send_header('Content-Type',kind);self.send_header('Content-Length',str(len(body)))
   self.send_header('Cross-Origin-Opener-Policy','same-origin');self.send_header('Cross-Origin-Embedder-Policy','require-corp');self.send_header('Cache-Control','no-store');self.end_headers();self.wfile.write(body)
  def do_GET(self):
   p=urlparse(self.path).path
   if p=='/manifest.json':return self.body(json.dumps(manifest).encode(),'application/json')
   if p not in files:return self.send_error(404)
   kind='text/javascript' if p.endswith('.mjs') else 'text/html; charset=utf-8' if p=='/' else mimetypes.guess_type(p)[0] or 'application/octet-stream'
   self.body(files[p].read_bytes(),kind)
  def do_POST(self):
   length=int(self.headers.get('Content-Length','0'))
   if self.path!='/results' or self.headers.get('Origin')!='http://127.0.0.1:3018' or not 0<length<20000000:return self.send_error(400)
   try:
    data=json.loads(self.rfile.read(length));provider=data['provider']
    assert provider in ('wasm','webgpu') and data['experiment']=='v15-spatial-repair'
    assert data['source']==source and data['modelSha256']==selection['onnx']['sha256']
    assert all(sha(ROOT/k)==v for k,v in source.items())
    assert len(data['rows'])==len(samples) and {r['sampleId'] for r in data['rows']}=={s['sampleId'] for s in samples}
    path=result_dir/f'{provider}.json'
    with path.open('x') as f:json.dump(data,f,ensure_ascii=False,indent=2)
    self.body(json.dumps({'saved':str(path),'photos':len(samples),'encoderPasses':len(samples)*2,'provider':provider}).encode(),'application/json')
   except Exception as e:self.send_error(400,str(e))
  def log_message(self,fmt,*args):
   if args and ('POST' in str(args[0]) or '404' in str(args)):super().log_message(fmt,*args)
 print('http://127.0.0.1:3018',flush=True);ThreadingHTTPServer(('127.0.0.1',3018),Handler).serve_forever()

if __name__=='__main__':main()
