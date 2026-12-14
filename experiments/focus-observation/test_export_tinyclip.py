"""Conversion contracts on tiny actual ONNX graphs, without real model loading."""
import copy
from pathlib import Path
import tempfile
import unittest

import numpy as np
import onnx
from onnx import helper as h, numpy_helper as nh, TensorProto as T
import onnxruntime as ort
import torch

from export_tinyclip import compose_graph, frozen_head
from train import Head


def fixture_graphs():
    visual=h.make_model(h.make_graph([
        h.make_node('ReduceMean',['pixel_values'],['mean'],axes=[1,2,3],keepdims=0),
        h.make_node('Unsqueeze',['mean'],['column'],axes=[1]),
        h.make_node('Tile',['column','repeats'],['image_embeds'])], 'visual',
        [h.make_tensor_value_info('pixel_values',T.FLOAT,['n',3,224,224])],
        [h.make_tensor_value_info('image_embeds',T.FLOAT,['n',512])],
        [nh.from_array(np.array([1,512],np.int64),'repeats')]),opset_imports=[h.make_opsetid('',11)],ir_version=6)
    w=np.zeros((1024,3),np.float32);w[:512,0]=1/512;w[512:,1]=1/512;w[:512,2]=1/512;w[512:,2]=-1/512
    head=h.make_model(h.make_graph([h.make_node('MatMul',['features','w'],['logits'])],'head',
        [h.make_tensor_value_info('features',T.FLOAT,['n',1024])],
        [h.make_tensor_value_info('logits',T.FLOAT,['n',3])],[nh.from_array(w,'w')]),
        opset_imports=[h.make_opsetid('',17)],ir_version=8)
    return visual,head


class TinyClipExportTests(unittest.TestCase):
    def test_two_views_keep_order_and_encoder_weights_occur_once(self):
        visual,head=fixture_graphs();original=visual.SerializeToString()
        graph=compose_graph(visual,head)
        self.assertEqual(original,visual.SerializeToString())
        names=[p.name for p in graph.graph.initializer]
        self.assertEqual(names.count('encoder/repeats'),1)
        options=ort.SessionOptions();options.intra_op_num_threads=1;options.inter_op_num_threads=1
        session=ort.InferenceSession(graph.SerializeToString(),sess_options=options,providers=['CPUExecutionProvider'])
        feeds={'images':np.full((1,3,224,224),2,np.float32),'details':np.full((1,3,224,224),5,np.float32)}
        np.testing.assert_allclose(session.run(['logits'],feeds)[0],[[2,5,-3]],atol=1e-5)
        with self.assertRaises(Exception):
            session.run(['logits'],{**feeds,'images':np.zeros((1,3,223,224),np.float32)})
        with self.assertRaises(Exception):
            session.run(['logits'],{k:np.repeat(v,2,axis=0)for k,v in feeds.items()})

    def test_incompatible_feature_width_and_io_are_rejected(self):
        v,h=fixture_graphs()
        for which in ('width','name','domain'):
            broken=copy.deepcopy(v)
            if which=='width':broken.graph.output[0].type.tensor_type.shape.dim[-1].dim_value=256
            elif which=='name':broken.graph.output[0].name='wrong'
            else:broken.opset_import.add(domain='custom',version=1)
            with self.assertRaises(ValueError):compose_graph(broken,h)

    def test_frozen_mlp16_checkpoint_and_invalid_scales(self):
        with tempfile.TemporaryDirectory()as d:
            path=Path(d)/'fusion.pt';m=Head(18,16)
            ck={'inputs':18,'hidden':16,'classes':['no','yes','unknown'],'state_dict':m.state_dict()}
            torch.save(ck,path);loaded=frozen_head(path,18)
            self.assertFalse(loaded.training)
            self.assertTrue(all(not p.requires_grad for p in loaded.parameters()))
            for value in (0.,float('nan')):
                ck['state_dict']['scale'][0]=value;torch.save(ck,path)
                with self.assertRaises(ValueError):frozen_head(path,18)


if __name__=='__main__':unittest.main()
