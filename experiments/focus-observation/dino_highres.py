"""Frozen DINO at 384 pixels; same 4x4 pooled layout and head dimensions.

Higher input size preserves more supplied pixels; it cannot recover information
outside the photograph. Original 256px caches, source images and A are immutable.
"""
from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
from pathlib import Path
import time

import numpy as np
from PIL import Image, ImageOps
import torch

import dino_features as dino
import encoder_features as encoder

SIZE = 384
DIMENSIONS = 13824
KIND = 'dinov3-small-384px-spatial4x4-full-roi-v1'


def prepare_image(image, size=SIZE):
    if size not in (256, 384):
        raise ValueError('Only original 256 or candidate 384 inputs are supported')
    image = ImageOps.exif_transpose(image).convert('RGB')
    width, height = image.size
    if min(width, height) < 2:
        raise ValueError('Image needs at least two pixels per axis')
    roi = (math.floor(.15*width), 0, math.floor(.85*width), height)
    if roi[2] <= roi[0]:
        raise ValueError('Empty ROI')
    tensors, metadata = [], {}
    for name, crop in (('full', image), ('roi', image.crop(roi))):
        scale = size/max(crop.size)
        resized = tuple(max(1, math.floor(v*scale+.5)) for v in crop.size)
        pixels = crop.resize(resized, Image.Resampling.BICUBIC)
        left, top = (size-resized[0])//2, (size-resized[1])//2
        canvas = Image.new('RGB', (size, size), (114,114,114)); canvas.paste(pixels, (left, top))
        rgb = np.asarray(canvas, dtype=np.float32)
        values = ((rgb/np.float32(255.)-dino.MEAN)/dino.STD).transpose(2,0,1).copy()
        tensors.append(values)
        metadata[name] = {'inputSha256': hashlib.sha256(values.tobytes()).hexdigest(),
                          'resize': list(resized), 'paddingTopLeft': [top,left]}
    return torch.from_numpy(np.stack(tensors)), {
        'decodedRgbSize': [width,height], 'roiPixelBox': list(roi), 'views': metadata}


def combine_views(tokens, size=SIZE):
    if size not in (256,384):
        raise ValueError('Unsupported input size')
    side = size//16; per_cell = side//4
    if tokens.shape != (2, side*side+5, 384) or not torch.isfinite(tokens).all():
        raise ValueError('Expected full/ROI patch grid with CLS and four registers')
    patches = tokens[:,5:]
    cells = patches.reshape(2,4,per_cell,4,per_cell,384).mean(dim=(2,4)).reshape(2,16,384)
    vectors = [tokens[:,0], patches.mean(1), cells]
    normalized = []
    for value in vectors:
        norm = torch.linalg.vector_norm(value,dim=-1,keepdim=True)
        if (norm <= 1e-12).any():
            raise ValueError('Zero feature norm')
        normalized.append(value/norm)
    global_values = torch.cat(normalized[:2],1)
    return torch.cat((global_values.reshape(-1),normalized[2].reshape(-1)))


def pipeline(versions):
    return {'kind': KIND, 'modelSha256':dino.MODEL_SHA, 'revision':dino.REVISION,
        'runtimeVersions':versions, 'preprocessing':{
            'decode':'Pillow EXIF transpose then RGB','size':SIZE,
            'resize':'Pillow bicubic letterbox; floor(v*scale+.5), centered floor padding',
            'paddingValue':114,'mean':dino.MEAN.tolist(),'std':dino.STD.tolist(),
            'arithmetic':'float32 RGB/255, normalize, NCHW','roi':[.15,0.,.85,1.],
            'roiRounding':'floor after EXIF transpose','viewOrder':['full','roi'],
            'patchGridPerView':[24,24],'spatialGridPerView':[4,4],'patchesPerCell':[6,6],
            'excludedPrefixTokens':5,'cellOrder':'row-major','dimensionPerVector':384,
            'vectorOrder':'full CLS/mean, ROI CLS/mean, full16cells, ROI16cells',
            'normalization':'L2 each vector separately; none after concatenation',
            'letterboxPadding':'Included; no inferred visibility mask',
            'positionEncoding':'Installed frozen DINO dynamic grid; no parameter update',
            'originalInformationLimit':'No restoration of cropped or occluded evidence'},
        'featureCodeSha256':encoder.sha(__file__)}


def validate_cache(cache):
    versions = cache['index'].get('featurePipeline',{}).get('runtimeVersions',{})
    if (cache['index'].get('featurePipeline') != pipeline(versions)
            or cache['features'].shape != (len(cache['index']['rows']),DIMENSIONS)):
        raise ValueError('Incompatible 384px feature contract')
    norms = np.linalg.norm(cache['features'].reshape(-1,384).astype(np.float64),axis=1)
    if not np.allclose(norms,1.,atol=1e-5,rtol=0):
        raise ValueError('Invalid normalized feature vectors')


def run(source_cache, out, labels=None, limit=None):
    out = encoder._new_output(out); started=time.monotonic(); model=None
    try:
        cache=encoder.load_cache(source_cache);encoder.require_tiny(cache)
        indices=list(range(len(cache['index']['rows'])))
        additional={}
        if labels is not None:
            reviewed=encoder.read(labels)['samples'];lookup={r['sampleId']:r for r in reviewed}
            if len(lookup)!=len(reviewed):
                raise ValueError('Duplicate requested sample')
            indices=[i for i in indices if cache['index']['rows'][i]['sampleId'] in lookup]
            if len(indices)!=len(lookup):
                raise ValueError('Requested sample missing from source cache')
            for i in indices:
                r=cache['index']['rows'][i]
                if lookup[r['sampleId']]['sha256']!=r['sha256']:
                    raise ValueError('Requested photo identity mismatch')
            additional[str(labels.resolve())]=encoder.sha(labels)
        count=encoder._count(indices,limit);indices=indices[:count]
        model,model_sources,versions=dino.load_model()
        if not model.dynamic_img_size:
            raise ValueError('Frozen model does not support dynamic input size')
        state=dino.state_hash(model)
        sources=encoder._merge_sources(cache['sources'],model_sources,additional,
            {str(Path(p).resolve()):encoder.sha(p) for p in (__file__,dino.__file__,encoder.__file__)})
        contract=pipeline(versions)
        encoder.write(out/'before.json',{'sources':sources,'stateHash':state,'sourceCache':str(cache['directory']),
            'samples':count,'selectedSourceIndices':indices,'featurePipeline':contract,'finalTest':False,
            'scope':'Resolution comparison; source exposure history remains authoritative'})
        rows=[];features=[];inference_seconds=0.
        for i,original_index in enumerate(indices):
            original=cache['index']['rows'][original_index]
            with Image.open(original['path']) as image:
                inputs,pixels=prepare_image(image)
            t=time.monotonic()
            with torch.inference_mode():
                tokens=model.forward_features(inputs);values=combine_views(tokens).numpy().copy()
            inference_seconds+=time.monotonic()-t
            features.append(values)
            rows.append({**copy.deepcopy(original),'index':i,'dino384Views':pixels,
                'dino384EmbeddingSha256':hashlib.sha256(values.tobytes()).hexdigest()})
            if (i+1)%128==0 or i+1==count:
                print(json.dumps({'extracted':i+1,'total':count,'seconds':round(time.monotonic()-started,2)}),flush=True)
        if state!=dino.state_hash(model):
            raise ValueError('Encoder state changed')
        del model;model=None
        values=np.asarray(features,np.float32)
        validate_cache({'index':{'featurePipeline':contract,'rows':rows},'features':values})
        return encoder._finish(out,rows,values,cache['logits'][indices].copy(),contract,sources,{
            'operation':'frozen-dino384-spatial4x4','seconds':time.monotonic()-started,
            'inferenceSeconds':inference_seconds,'inferenceViews':count*2,'device':'cpu',
            'torchThreads':torch.get_num_threads(),'frozenDinoStateUnchanged':True,'modelReleasedBeforeCompletion':True})
    except BaseException as error:
        if model is not None:
            del model
        encoder._failed(out,error);raise


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('--source-cache',type=Path,required=True);p.add_argument('--out',type=Path,required=True)
    p.add_argument('--labels',type=Path);p.add_argument('--limit',type=int)
    args=p.parse_args();torch.set_num_threads(1);torch.set_num_interop_threads(1)
    run(args.source_cache,args.out,args.labels,args.limit)
