"""Copy built-in image-generation outputs into the workspace with receipts."""
import argparse,hashlib,json,shutil
from datetime import datetime,timezone
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2];D=ROOT/'.local/vision-classifiers-v10/dataset'
def main():
 p=argparse.ArgumentParser();p.add_argument('receipts');a=p.parse_args()
 for r in json.loads(a.receipts):
  source=Path(r['source']);target=D/'boards'/f"{r['boardId']}.png";assert source.is_file() and not target.exists();shutil.copy2(source,target)
  digest=hashlib.sha256(target.read_bytes()).hexdigest();assert digest==hashlib.sha256(source.read_bytes()).hexdigest()
  r.update({'at':datetime.now(timezone.utc).isoformat(),'copiedTo':str(target),'sha256':digest,'tool':'built-in image_gen'})
  with (D/f"image-receipt-{r['boardId']}.json").open('x') as f:json.dump(r,f,ensure_ascii=False,indent=2)
  print(r['boardId'],digest)
if __name__=='__main__':main()
