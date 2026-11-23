"""Frozen TinyCLIP full+ROI B and selected probability-fusion export.

The visual encoder runs the two views as a batch and its weights occur once.
The public graph accepts one photo (two 1x3x224x224 inputs). No fitting, labels,
threshold selection or candidate promotion happens here. Original A is read-only.
"""
from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
from pathlib import Path
import time

import export as shared
import encoder_features as encoder
import numpy as np
import onnx
from onnx import helper, numpy_helper, TensorProto
import torch

from calibration import apply_factorized
from features import BASE, LEGACY, read, sha, write, verify_unchanged, load_legacy, state_hash
from train import Head, CLASSES, legacy_encoding, probability, predictions


def frozen_head(path, inputs):
    ck = torch.load(path, map_location='cpu', weights_only=True)
    if (ck.get('classes') != list(CLASSES) or ck.get('inputs') != inputs
            or type(ck.get('hidden')) is not int or ck['hidden'] not in (0, 16, 64)):
        raise ValueError('Unsupported TinyCLIP/fusion head contract')
    if not all(isinstance(v, torch.Tensor) and torch.isfinite(v).all() for v in ck['state_dict'].values()):
        raise ValueError('Nonfinite head parameters')
    model = Head(inputs, ck['hidden'])
    model.load_state_dict(ck['state_dict'], strict=True)
    if not (model.scale > 0).all():
        raise ValueError('Nonpositive head scale')
    return model.eval().requires_grad_(False)


def compose_graph(visual, head):
    """One encoder, full then ROI, normalized embeddings concatenated unchanged."""
    def io(model):
        return [x.name for x in model.graph.input], [x.name for x in model.graph.output]
    if io(visual) != (['pixel_values'], ['image_embeds']) or io(head) != (['features'], ['logits']):
        raise ValueError('Unexpected encoder/head I/O')
    if (visual.graph.output[0].type.tensor_type.shape.dim[-1].dim_value != 512
            or head.graph.input[0].type.tensor_type.shape.dim[-1].dim_value != 1024):
        raise ValueError('Expected normalized 512 per view and 1024 head features')
    models = []
    for model, prefix in ((visual, 'encoder/'), (head, 'head/')):
        if any(o.domain not in ('', 'ai.onnx') for o in model.opset_import):
            raise ValueError('Unexpected custom ONNX operator domain')
        models.append(onnx.compose.add_prefix(onnx.version_converter.convert_version(model, 17), prefix))
    v, h = models
    nodes = [helper.make_node('Concat', ['images', 'details'], ['encoder/pixel_values'], axis=0),
             *v.graph.node,
             helper.make_node('Reshape', ['encoder/image_embeds', 'view_feature_shape'], ['head/features']),
             *h.graph.node, helper.make_node('Identity', ['head/logits'], ['logits'])]
    graph = helper.make_graph(nodes, 'focus-tinyclip-two-views-one-encoder',
        [helper.make_tensor_value_info(n, TensorProto.FLOAT, [1,3,224,224]) for n in ('images','details')],
        [helper.make_tensor_value_info('logits', TensorProto.FLOAT, [1,3])],
        initializer=[*v.graph.initializer, *h.graph.initializer,
                     numpy_helper.from_array(np.array([1,1024],dtype=np.int64),'view_feature_shape')])
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid('',17)],
                              ir_version=max(v.ir_version,h.ir_version,8))
    onnx.checker.check_model(model)
    return model


def input_hash(array):
    return hashlib.sha256(array.tobytes()).hexdigest()


def native_output(sample, name, logits, variant):
    raw = probability(torch.from_numpy(logits))
    if variant['calibrationMode'] != 'factorized':
        raise ValueError('Expected frozen factorized calibration')
    p = apply_factorized(raw, variant['calibration'])
    pred = predictions(p, variant['threshold'])[0]
    output = [{'sampleId':sample['sampleId'], 'path':sample['path'], 'variant':name+'/factorized',
               'prediction':CLASSES[pred], 'probabilities':p[0].tolist(),
               'q':None if pred==2 else float(p[0,1]/p[0,:2].sum())}]
    if name=='b':
        pred = int(raw[0].argmax())
        output.append({'sampleId':sample['sampleId'], 'path':sample['path'], 'variant':'b/identity',
                       'prediction':CLASSES[pred], 'probabilities':raw[0].tolist(),
                       'q':None if pred==2 else float(raw[0,1]/raw[0,:2].sum())})
    return output


def run(args):
    torch.set_num_threads(1);torch.set_num_interop_threads(1)
    started=time.monotonic();out=shared.output_path(args.out);out.mkdir(parents=True,exist_ok=False)
    frozen={};rows=[]
    try:
        training=shared.repo_path(args.training);fusion_path=shared.repo_path(args.fusion)
        t=read(training/'result.json');fit=read(training/'pre-fit.json');f=read(fusion_path/'result.json')
        selected=f.get('selectedVariant')
        if selected is None or f['variants'][selected].get('fusionFeatureMode')!='probability':
            raise ValueError('Export requires an already selected probability-fusion candidate')
        variants={'b':t['variants']['b'],'a+b':f['variants'][selected]}
        index=shared.repo_path(fit['featureIndex']['path'])
        shared.checked_hash(index,fit['featureIndex']['sha256'])
        if read(index).get('featurePipeline')!=encoder.tiny_pipeline(('full','roi')):
            raise ValueError('Training encoder/preprocessing identity mismatch')
        files=[Path(__file__),Path(shared.__file__),Path(encoder.__file__),index,
               training/'result.json',training/'pre-fit.json',fusion_path/'result.json',fusion_path/'pre-fit.json',
               shared.repo_path(args.parity_manifest)]
        shared.add_hashes(frozen,{str(p):sha(p)for p in files})
        shared.add_hashes(frozen,fit['sources']);shared.add_hashes(frozen,read(fusion_path/'pre-fit.json')['sources'])
        shared.add_hashes(frozen,encoder.fixed_sources())
        shared.add_hashes(frozen,read(BASE/'features/v1/before.json')['sources'])
        samples=shared.load_parity_manifest(args.parity_manifest)
        shared.add_hashes(frozen,{s['path']:s['sha256']for s in samples})
        checkpoints={};heads={}
        for name,v in variants.items():
            path=shared.repo_path(v['checkpoint']);shared.checked_hash(path,v['checkpointSha256'])
            shared.add_hashes(frozen,{str(path):v['checkpointSha256']})
            checkpoints[name]={'path':str(path),'sha256':v['checkpointSha256']}
            heads[name]=frozen_head(path,1024 if name=='b' else 18)
        legacy,common,loaded=load_legacy();shared.add_hashes(frozen,loaded)
        models={'a':legacy,**heads};states={k:state_hash(v)for k,v in models.items()}
        verify_unchanged(frozen)
        contract=shared.runtime_contract(common)
        contract['aPreprocessing']=contract['preprocessing']
        contract['preprocessing']=encoder.preprocessing_contract(('full','roi'))
        contract['imageInputs']={n:{'dtype':'float32','shape':[1,3,224,224]}for n in ('images','details')}
        contract.update(bEncoderKind='tinyclip-full-roi-v1',bInputProfile={
            'size':224,'paddingValue':114,'resize':'letterbox','interpolation':'bilinear',
            'mean':encoder.MEAN,'std':encoder.STD,'views':[{'kind':'full'}]},
            bImageContract={'batchSize':1,'viewOrder':['full','roi'],'encoderCopies':1,
                            'featurePipeline':encoder.tiny_pipeline(('full','roi'))})
        write(out/'before-export.json',{'sources':frozen,'modelStates':states,'samples':samples,
              'trainingSelectedVariant':selected,'contract':contract,'operationalReady':False})
        with torch.inference_mode():
            shared.export_graph(heads['b'],(torch.zeros(1,1024),),out/'b-head.onnx',['features'])
            shared.export_graph(heads['a+b'],(torch.zeros(1,18),),out/'fusion.onnx',['features'])
        merged=compose_graph(onnx.load(str(encoder.MODEL)),onnx.load(str(out/'b-head.onnx')))
        onnx.save(merged,str(out/'b.onnx'))
        paths={'b':out/'b.onnx','a+b':out/'fusion.onnx'}
        graph_hashes={str(p):sha(p)for p in paths.values()}
        write(out/'graphs-before-parity.json',{'sources':graph_hashes})
        bs=shared.make_session(out/'b.onnx',{'images':shared.IMAGE_SHAPE,'details':shared.IMAGE_SHAPE},3)
        fs=shared.make_session(out/'fusion.onnx',{'features':(18,)},3)
        a_session=shared.make_session(LEGACY/'training/run1/v15-selected.onnx',{'images':shared.IMAGE_SHAPE,'details':shared.IMAGE_SHAPE},68)
        visual,_=encoder.create_session();resize,_=encoder.load_preprocessing()
        selection=read(LEGACY/'training/run1/selection.json');policies=common.policies();native=[]
        (out/'native').mkdir()
        write(out/'native/before-inference.json',{'sources':frozen,'purpose':'numeric-parity-only',
              'labelsRead':False,'independentFinalTest':False,'retuningAllowed':False})
        for sample in samples:
            a_images,a_details=(common.tensor(sample,view)[None]for view in ('full','roi'))
            values,_=encoder.prepare_views(sample['path'],resize)
            feats=np.concatenate([visual.run(['image_embeds'],{'pixel_values':values[v]})[0]for v in ('full','roi')],axis=1)
            encoder.validate_embeddings(feats,1024)
            with torch.inference_mode():
                bl=heads['b'](torch.from_numpy(feats)).numpy()
                features,prior=legacy.prior.feature_outputs(a_images,a_details)
                al=torch.cat((prior,legacy.phone(features),legacy.reading(features)),1).numpy()
            a_onnx=a_session.run(['logits'],{'images':a_images.numpy(),'details':a_details.numpy()})[0]
            a=common.decisions(al[0],selection,*policies)['v15-spatial-repair']
            a_check=common.decisions(a_onnx[0],selection,*policies)['v15-spatial-repair']
            bo=bs.run(['logits'],{'images':values['full'],'details':values['roi']})[0]
            fi=torch.cat((torch.softmax(torch.from_numpy(bl),1),legacy_encoding([{'aPredictions':a}])),1)
            linked=torch.cat((torch.softmax(torch.from_numpy(bo),1),legacy_encoding([{'aPredictions':a_check}])),1)
            with torch.inference_mode():fl=heads['a+b'](fi).numpy()
            fo=fs.run(['logits'],{'features':fi.numpy()})[0]
            linked_o=fs.run(['logits'],{'features':linked.numpy()})[0]
            row={**sample,'fullInputSha256':input_hash(a_images.numpy()),'roiInputSha256':input_hash(a_details.numpy()),
                 'bInputHashes':{'fullInputSha256':input_hash(values['full']),'roiInputSha256':input_hash(values['roi'])},
                 'aNativeDecisions':a,'aOnnxDecisions':a_check,'allFiveADecisionsEqual':a==a_check,
                 'comparisons':{name:shared.compare_logits(n,e,w)for name,n,e,w in (
                     ('b',bl,bo,3),('a-unchanged',al,a_onnx,68),('fusion-head',fl,fo,3),('fusion-linked',fl,linked_o,3))}}
            rows.append(row)
            if not row['allFiveADecisionsEqual']or not all(c['passed']for c in row['comparisons'].values()):
                raise RuntimeError('Conversion parity failed: '+sample['sampleId'])
            native.extend(native_output(sample,'b',bl,variants['b']))
            native.extend(native_output(sample,'a+b',fl,variants['a+b']))
            print({'parity':len(rows),'total':len(samples)},flush=True)
        parity=shared.summarize_parity(rows,len(samples),['b','a-unchanged','fusion-head','fusion-linked'])
        write(out/'parity.json',{'summary':parity,'rows':rows})
        write(out/'native/predictions.json',{'classOrder':list(CLASSES),'rows':native,'labelsRead':False})
        verify_unchanged(frozen)
        verify_unchanged(graph_hashes)
        if states!={k:state_hash(v)for k,v in models.items()}:raise RuntimeError('Model state changed')
        write(out/'after-export.json',{'sources':frozen,'graphHashes':graph_hashes,'modelStates':states,
                                      'sourceHashesUnchanged':True,'modelStateUnchanged':True})
        manifest={'schemaVersion':1,'status':'parity-passed','operationalReady':False,
            'completedAtUtc':datetime.now(timezone.utc).isoformat(),'trainingSelectedVariant':'a+b',
            'sourceSelectedVariant':selected,'exportDoesNotSelectOrPromoteVariants':True,
            'trainingResult':{'path':str(fusion_path/'result.json'),'sha256':sha(fusion_path/'result.json')},
            'variants':{n:{'onnx':{'path':str(p),'sha256':graph_hashes[str(p)],'bytes':p.stat().st_size},
                          'checkpoint':checkpoints[n],'postprocessing':shared.runtime_correction(variants[n]),
                          'selectedDuringDevelopment':n=='a+b'}for n,p in paths.items()},
            'contract':contract,'parity':parity,'parityEvidence':{'path':str(out/'parity.json'),'sha256':sha(out/'parity.json')},
            'before':{'path':str(out/'before-export.json'),'sha256':sha(out/'before-export.json')},
            'after':{'path':str(out/'after-export.json'),'sha256':sha(out/'after-export.json')},
            'sourceHashesUnchanged':True,'modelStateUnchanged':True,'seconds':time.monotonic()-started,
            'scope':'Frozen graph conversion and labels-free parity; existing development quality failures remain',
            'runtime':{'torch':torch.__version__,'onnx':onnx.__version__,'cpuThreads':1,'opset':17},
            'limitations':['One-photo batch only','Encoder reference is original ORT graph, heads and A use native torch',
                           'No new independent quality evaluation or calibration fitting','Chrome not tested by exporter']}
        shared.publish_manifest(out,manifest)
        print({'out':str(out),'seconds':manifest['seconds'],'parity':parity['passed'],'rows':len(rows)},flush=True)
    except BaseException as exc:
        if not (out/'manifest.json').exists():
            write(out/'failure.json',{'error':str(exc),'completedRows':len(rows),'sources':frozen,'operationalReady':False})
        raise


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    for key in ('training','fusion','parity-manifest','out'):parser.add_argument('--'+key,type=Path,required=True)
    run(parser.parse_args())
