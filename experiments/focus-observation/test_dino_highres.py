import unittest
import numpy as np
from PIL import Image
import torch
import dino_features
import dino_spatial
from dino_highres import prepare_image,combine_views,validate_cache,pipeline,DIMENSIONS


class DinoHighresTests(unittest.TestCase):
    def test_original_resolution_preprocessing_is_bit_exact(self):
        image=Image.fromarray(np.arange(97*131*3,dtype=np.uint8).reshape(97,131,3))
        actual,metadata=prepare_image(image,256);expected,prior=dino_features.prepare_image(image)
        torch.testing.assert_close(actual,expected,rtol=0,atol=0);self.assertEqual(metadata,prior)

    def test_384_geometry_and_invalid_images(self):
        image=Image.new('RGB',(300,200),(114,114,114))
        values,meta=prepare_image(image)
        self.assertEqual(tuple(values.shape),(2,3,384,384));self.assertEqual(meta['roiPixelBox'],[45,0,255,200])
        self.assertEqual(meta['views']['full']['resize'],[384,256])
        self.assertEqual(meta['views']['full']['paddingTopLeft'],[64,0])
        for im,size in ((Image.new('RGB',(1,9)),384),(image,320)):
            with self.assertRaises(ValueError):prepare_image(im,size)

    def test_original_resolution_pooling_is_bit_exact(self):
        generator=torch.Generator().manual_seed(17);tokens=torch.randn(2,261,384,generator=generator)
        expected,_=dino_spatial.combine_views(tokens)
        torch.testing.assert_close(combine_views(tokens,256),expected,rtol=0,atol=0)

    def test_384_spatial_cell_view_order_and_register_exclusion(self):
        tokens=torch.zeros(2,581,384);tokens[:,0,100]=3;tokens[:,1:5,200]=999999.
        for view in range(2):
            for y in range(24):
                for x in range(24):tokens[view,5+y*24+x,view*16+(y//6)*4+x//6]=2.
        actual=combine_views(tokens);self.assertEqual(tuple(actual.shape),(DIMENSIONS,))
        cells=actual[1536:].reshape(2,16,384)
        for view in range(2):
            for cell in range(16):self.assertEqual(cells[view,cell,view*16+cell].item(),1.)
        tokens[:,1:5]=-999999.
        torch.testing.assert_close(combine_views(tokens),actual,rtol=0,atol=0)

    def test_bad_tokens_or_pipeline_are_rejected(self):
        for tokens in (torch.ones(2,261,384),torch.zeros(2,581,384),torch.full((2,581,384),float('nan'))):
            with self.assertRaises(ValueError):combine_views(tokens)
        values=combine_views(torch.ones(2,581,384)).numpy()[None]
        cache={'index':{'featurePipeline':pipeline({}),'rows':[{}]},'features':values}
        validate_cache(cache)
        cache['index']['featurePipeline']['preprocessing']['size']=256
        with self.assertRaises(ValueError):validate_cache(cache)


if __name__=='__main__':unittest.main()
