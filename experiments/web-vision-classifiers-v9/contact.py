"""Contact sheets for pixel review; never modifies source images or labels."""
import json
from pathlib import Path
from PIL import Image,ImageDraw,ImageFont

ROOT=Path(__file__).resolve().parents[2];BASE=ROOT/'.local/vision-classifiers-v9/dataset'

def main():
 data=json.loads((ROOT/'.local/vision-classifiers-v7/dataset/trainval.json').read_text())
 groups={}
 for s in data['samples']:groups.setdefault(s['groupId'],[]).append(s)
 out=BASE/'legacy-previews';out.mkdir(exist_ok=False);manifest=[]
 for i,(group,rows) in enumerate(groups.items(),1):
  sheet=Image.new('RGB',(1200,1120),'white');draw=ImageDraw.Draw(sheet);font=ImageFont.load_default(size=14)
  for j,s in enumerate(rows):
   r,c=divmod(j,3);im=Image.open(s['path']).convert('RGB');im.thumbnail((392,250));sheet.paste(im,(c*400,r*280+25))
   draw.text((c*400+3,r*280+4),f'{j+1:02d} {s["scenario"]}',fill='black',font=font)
  path=out/f'legacy-{i:02d}.png';sheet.save(path)
  manifest.append({'sheetId':f'legacy-{i:02d}','groupId':group,'split':rows[0]['split'],'path':str(path),'sampleIds':[s['sampleId'] for s in rows]})
 (BASE/'legacy-preview-manifest.json').write_text(json.dumps(manifest,indent=2))
 print('Legacy sheets',len(manifest))

if __name__=='__main__':main()
