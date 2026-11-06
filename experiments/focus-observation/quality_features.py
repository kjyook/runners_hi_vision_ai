"""Append deterministic photometric descriptors to a frozen image encoder.

These are candidate features, never rules asserting readability or study truth.
Each descriptor covers the full image or one of sixteen fixed spatial tiles.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
from PIL import Image, ImageOps

from features import BASE, read, sha, verify_unchanged, write

STATS = ('mean', 'std', 'p10', 'p90', 'dark_fraction', 'bright_fraction',
         'mean_absolute_gradient', 'laplacian_variance')
REGIONS = ['full'] + [f'row{r}-col{c}' for r in range(4) for c in range(4)]
DIMENSIONS = len(STATS)*len(REGIONS)
PREPROCESS = {'exifTranspose': True, 'color': 'Pillow L grayscale',
              'resize': [224,224], 'resample': 'bilinear', 'aspect': 'stretch without padding',
              'pixelRange': [0,1], 'regions': REGIONS, 'statistics': list(STATS),
              'darkBelow': .10, 'brightAbove': .90,
              'gradient': 'mean of horizontal and vertical absolute first differences',
              'laplacian': 'four neighbors minus four times center; variance of interior only'}


def describe(image):
    gray = ImageOps.exif_transpose(image).convert('L').resize((224,224), Image.Resampling.BILINEAR)
    pixels = np.asarray(gray, dtype=np.float32)/255.
    regions = [pixels] + [pixels[r*56:(r+1)*56,c*56:(c+1)*56] for r in range(4) for c in range(4)]
    result = []
    for p in regions:
        lap = p[2:,1:-1]+p[:-2,1:-1]+p[1:-1,2:]+p[1:-1,:-2]-4*p[1:-1,1:-1]
        grad = (np.abs(np.diff(p,axis=0)).mean()+np.abs(np.diff(p,axis=1)).mean())/2
        result.extend((p.mean(),p.std(),np.quantile(p,.10),np.quantile(p,.90),
                       (p<.10).mean(),(p>.90).mean(),grad,lap.var()))
    values=np.asarray(result,dtype=np.float32)
    if values.shape!=(DIMENSIONS,) or not np.isfinite(values).all():
        raise ValueError('Invalid quality descriptor')
    return values


def run(source_cache, out):
    out=out.resolve()
    allowed=(BASE/'quality-features').resolve()
    if not out.is_relative_to(allowed) or out==allowed:
        raise ValueError('Use a new quality-features child directory')
    if out.exists():
        raise ValueError('Output must be new')
    index,before=read(source_cache/'index.json'),read(source_cache/'before.json')
    if not index.get('featurePipeline'):
        raise ValueError('Explicit source encoder pipeline required')
    if (sha(source_cache/'features.npy')!=index['featuresSha256']
            or sha(source_cache/'a-logits.npy')!=index['aLogitsSha256']):
        raise ValueError('Source cache checksum mismatch')
    ids=[r['sampleId'] for r in index['rows']]
    if len(set(ids))!=len(ids) or [r['index'] for r in index['rows']]!=list(range(len(ids))):
        raise ValueError('Duplicate or misordered source rows')
    x=np.load(source_cache/'features.npy',allow_pickle=False)
    a=np.load(source_cache/'a-logits.npy',allow_pickle=False)
    if x.shape!=(len(ids),index['featureDimension']) or a.shape!=(len(ids),68):
        raise ValueError('Source cache dimensions mismatch')
    if not np.isfinite(x).all() or not np.isfinite(a).all():
        raise ValueError('Non-finite source cache')
    frozen={str(p.resolve()):sha(p) for p in (Path(__file__),source_cache/'index.json',
            source_cache/'features.npy',source_cache/'a-logits.npy',source_cache/'before.json')}
    frozen.update(before['sources'])
    out.mkdir(parents=True,exist_ok=False)
    write(out/'before.json',{'sources':frozen,'preprocessing':PREPROCESS,
                           'scope':'Development photometric features, not a readability gate or truth label'})
    quality=[]
    for row in index['rows']:
        path=Path(row['path'])
        if sha(path)!=row['sha256']:
            raise ValueError('Source pixels changed')
        with Image.open(path) as im:quality.append(describe(im))
        frozen[str(path)]=row['sha256']
    q=np.stack(quality)
    combined=np.concatenate((x,q),axis=1).astype(np.float32)
    np.save(out/'features.npy',combined);np.save(out/'a-logits.npy',a)
    verify_unchanged(frozen)
    if not np.array_equal(np.load(out/'a-logits.npy'),a) or not np.array_equal(combined[:,:x.shape[1]],x):
        raise ValueError('Original encoder or A outputs changed')
    pipeline={'kind':'frozen-encoder-plus-photometric-tiles-v1',
              'modelSha256':index['featurePipeline']['modelSha256'],
              'sourceFeaturePipeline':index['featurePipeline'],
              'preprocessing':{'source':index['featurePipeline']['preprocessing'],'photometric':PREPROCESS},
              'qualityCodeSha256':sha(Path(__file__)), 'sourceDimensions':x.shape[1],
              'appendedDimensions':DIMENSIONS}
    write(out/'summary.json',{'completedAtUtc':datetime.now(timezone.utc).isoformat(),
          'samples':len(ids),'featureDimension':combined.shape[1], 'appendedDimensions':DIMENSIONS,
          'originalAPredictionsLogitsAndEncoderFeaturesUnchanged':True,
          'imageHashesVerified':len(ids),'sourceHashesUnchanged':True,
          'independentFinalTest':False,'operationalReady':False})
    # Publish the completed cache only after all integrity checks.
    write(out/'index.json',{**index,'featureDimension':combined.shape[1], 'featurePipeline':pipeline,
                           'featuresSha256':sha(out/'features.npy'),'aLogitsSha256':sha(out/'a-logits.npy')})
    print({'out':str(out),'samples':len(ids),'features':combined.shape[1]})


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--source-cache',type=Path,required=True)
    p.add_argument('--out',type=Path,required=True);a=p.parse_args();run(a.source_cache,a.out)
