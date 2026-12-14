import unittest
from pipeline import *

class Contract(unittest.TestCase):
    def test_one_uncertain_axis_does_not_suppress_others(self):
        out=predict([1]*5,[-10,10,10,10,10],dict.fromkeys(AXES,.5))
        self.assertEqual(out['person_visible'],'unknown')
        self.assertEqual([out[a] for a in AXES[1:]],['yes']*4)

    def test_fully_unobservable_still_abstains_everywhere(self):
        self.assertEqual(set(predict([1]*5,[-10]*5,dict.fromkeys(AXES,.5)).values()),{'unknown'})

    def test_unknown_behavior_has_no_gradient(self):
        logits=torch.zeros((2,5),requires_grad=True);mask=torch.ones((2,5),dtype=torch.bool);mask[0,2]=False
        masked_loss(logits,torch.ones((2,5)),mask).backward();self.assertEqual(logits.grad[0,2].item(),0)

    def test_mix_cannot_sacrifice_protected_validation_accuracy(self):
        original=torch.ones((3,5));candidate=torch.tensor([[-10]*5,[10]*5,[10]*5],dtype=torch.float32)
        choices=choose_mix(original,candidate,torch.ones((3,5)),torch.ones((3,5),dtype=torch.bool),['legacy-validation','v8-validation','new-validation'])
        self.assertTrue(all(c['counts']['legacy-validation']==1 and c['alpha']==0 for c in choices.values()))

    def test_gate_unmet_target_is_recorded(self):
        scores=np.full((3,5),.9);truth=np.array([[True]*5,[False]*5,[True]*5]);mask=np.ones((3,5),dtype=bool)
        choices=choose_gate(scores,truth,mask,['legacy-validation','new-validation','v8-validation'])
        self.assertTrue(all(not c['goalMet'] and c['rejectRate']==0 for c in choices.values()))

    def test_training_head_does_not_change_baseline(self):
        base=load_v7();head=behavior_head(base);before={k:v.clone() for k,v in base.state_dict().items()}
        optimizer=torch.optim.SGD(head.parameters(),lr=.001);head(torch.ones(2,1280)).sum().backward();optimizer.step()
        self.assertTrue(all(torch.equal(v,base.state_dict()[k]) for k,v in before.items()))
        self.assertTrue(all(not p.requires_grad for p in base.parameters()))

    def test_nonfinite_logits_rejected(self):
        with self.assertRaises(AssertionError):predict([float('nan')]*5)

if __name__=='__main__':
    torch.set_num_threads(4);unittest.main()
