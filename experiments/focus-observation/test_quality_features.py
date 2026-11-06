import unittest

import numpy as np
from PIL import Image, ImageFilter

from quality_features import describe, DIMENSIONS, STATS


class QualityFeatureTests(unittest.TestCase):
    def test_flat_dark_and_bright_frames_have_no_edge_evidence(self):
        for value in (0,255):
            q=describe(Image.new('RGB',(320,180),(value,value,value))).reshape(-1,len(STATS))
            self.assertEqual(q.size,DIMENSIONS)
            np.testing.assert_allclose(q[:,0],value/255.)
            np.testing.assert_allclose(q[:,6:],0.)
            np.testing.assert_allclose(q[:,4],float(value==0))
            np.testing.assert_allclose(q[:,5],float(value==255))

    def test_blur_reduces_edge_features_without_asserting_activity(self):
        y,x=np.indices((224,224));grid=((x//8+y//8)%2*255).astype(np.uint8)
        sharp=Image.fromarray(grid);blurred=sharp.filter(ImageFilter.GaussianBlur(3))
        a,b=describe(sharp),describe(blurred)
        self.assertGreater(a[6],b[6]);self.assertGreater(a[7],b[7])
        self.assertAlmostEqual(float(a[0]),float(b[0]),places=2)

    def test_spatial_order_and_exif_transpose_are_reproducible(self):
        pixels=np.zeros((224,224),np.uint8);pixels[:56,:56]=255
        image=Image.fromarray(pixels);q=describe(image).reshape(-1,len(STATS))
        self.assertEqual(float(q[1,0]),1.)
        self.assertEqual(float(q[2:,0].sum()),0.)
        exif=image.getexif();exif[274]=3;image.info['exif']=exif.tobytes()
        rotated=describe(image).reshape(-1,len(STATS))
        self.assertEqual(float(rotated[-1,0]),1.)
        self.assertEqual(float(rotated[1:-1,0].sum()),0.)


if __name__=='__main__':unittest.main()
