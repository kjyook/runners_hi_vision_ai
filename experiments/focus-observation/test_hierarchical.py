from pathlib import Path
import tempfile
import unittest
import torch
from torch.nn import functional as F
from hierarchical import (BinaryHead,HierarchicalHead,joint_log_probabilities,
    component_data,fit_hierarchy,save_hierarchy,load_hierarchy)


class HierarchicalTests(unittest.TestCase):
    def test_joint_class_order_and_probability_mass(self):
        g=torch.logit(torch.tensor([.8,.2]));c=torch.logit(torch.tensor([.75,.25]))
        p=joint_log_probabilities(g,c).exp()
        torch.testing.assert_close(p,torch.tensor([[.2,.6,.2],[.15,.05,.8]]))
        torch.testing.assert_close(p.sum(1),torch.ones(2))

    def test_extreme_logits_stay_finite_and_unknown_is_not_no(self):
        values=joint_log_probabilities(torch.tensor([-1000.,1000.,1000.]),torch.tensor([1000.,-1000.,1000.]))
        self.assertTrue(torch.isfinite(values).all());self.assertEqual(values.argmax(1).tolist(),[2,0,1])
        with self.assertRaises(ValueError):joint_log_probabilities(torch.ones(2,1),torch.ones(2))

    def test_unknown_rows_are_excluded_from_activity_targets(self):
        x=torch.tensor([[1.,2.],[3.,4.],[999.,999.]]);y=torch.tensor([0,1,2]);data=component_data(x,y)
        torch.testing.assert_close(data['gate'][1],torch.tensor([1.,1.,0.]))
        torch.testing.assert_close(data['activity'][0],x[:2]);torch.testing.assert_close(data['activity'][1],torch.tensor([0.,1.]))
        with self.assertRaises(ValueError):component_data(x,torch.tensor([0,1,3]))

    def test_gate_loss_does_not_update_activity_parameters(self):
        model=HierarchicalHead(3,4);x=torch.ones(2,3)
        F.binary_cross_entropy_with_logits(model.gate(x),torch.tensor([0.,1.])).backward()
        self.assertTrue(any(p.grad is not None for p in model.gate.parameters()))
        self.assertTrue(all(p.grad is None for p in model.activity.parameters()))

    def test_component_normalization_uses_only_its_training_population(self):
        x=torch.tensor([[0.,1.],[2.,3.],[100.,200.],[102.,202.]])
        y=torch.tensor([0,1,2,2]);vx=x+1000
        model,_=fit_hierarchy(x,y,vx,y,epochs=1,hidden=0)
        torch.testing.assert_close(model.gate.mean,x.mean(0));torch.testing.assert_close(model.activity.mean,x[:2].mean(0))
        self.assertFalse(model.gate.mean.requires_grad)

    def test_checkpoint_reload_and_class_contract(self):
        with tempfile.TemporaryDirectory() as d:
            path=Path(d)/'model.pt';model=HierarchicalHead(3,4)
            rows=[{'sampleId':'a','study_visual_support':'yes'},{'sampleId':'b','study_visual_support':'unknown'}]
            save_hierarchy(path,model,rows,7,hidden=4);loaded=load_hierarchy(path);x=torch.randn(5,3)
            torch.testing.assert_close(model(x),loaded(x),rtol=0,atol=0)
            checkpoint=torch.load(path,weights_only=True);self.assertEqual(checkpoint['activityTrainingSampleIds'],['a'])
            checkpoint['classes']=['yes','no','unknown'];torch.save(checkpoint,path)
            with self.assertRaises(ValueError):load_hierarchy(path)


if __name__=='__main__':unittest.main()
