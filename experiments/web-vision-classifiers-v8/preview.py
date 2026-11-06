"""QA contact sheets of exact fixed-ROI preprocessing, not new source photos."""
import argparse
from pathlib import Path
from PIL import Image

BASE=Path(__file__).resolve().parents[2]/'.local/vision-classifiers-v8/dataset'
def preview(names):
    (BASE/'roi-previews').mkdir(exist_ok=True)
    for name in names:
        im=Image.open(BASE/'boards'/f'{name}.png').convert('RGB')
        out=Image.new('RGB',(1120,1280),'white')
        for i in range(16):
            r,c=divmod(i,4);box=(round(c*im.width/4)+4,round(r*im.height/4)+4,round((c+1)*im.width/4)-4,round((r+1)*im.height/4)-4)
            cell=im.crop(box);cell=cell.crop((int(cell.width*.15),0,int(cell.width*.85),cell.height));cell.thumbnail((272,312))
            out.paste(cell,(c*280,r*320))
        out.save(BASE/'roi-previews'/f'{name}.png')
if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('names',nargs='+');preview(p.parse_args().names)
