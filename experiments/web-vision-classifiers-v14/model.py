"""Reuse the pinned v13 graph; independently train two visibility candidates."""
from common import *
spec=importlib.util.spec_from_file_location('v14_previous_model',ROOT/'experiments/web-vision-classifiers-v13/model.py')
prior_model=importlib.util.module_from_spec(spec);spec.loader.exec_module(prior_model)
VisibilityHead=prior_model.VisibilityHead
class FrozenV13(prior_model.Comparison):
 def __init__(self):
  super().__init__();selection=read(V13/'training/run1/selection.json');assert sha(selection['checkpoint']['path'])==selection['checkpoint']['sha256']
  self.load_state_dict(torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)['state_dict']);self.eval().requires_grad_(False)
 def feature_outputs(self,images,details):
  x,p=self.prior.feature_outputs(images,details);return x,torch.cat((p,self.shared(x),self.regional(x)),1)
class SharedVisibility(nn.Module):
 def __init__(self):super().__init__();self.all=VisibilityHead(5120,64,2)
 def normalize_from(self,x):self.all.normalize_from(x)
 def forward(self,x):return self.all(x)
class RegionalVisibility(nn.Module):
 def __init__(self):super().__init__();self.phone=VisibilityHead(3840,64,1);self.reading=VisibilityHead(2560,32,1)
 def inputs(self,x):return torch.cat((x[:,:2560],x[:,3840:]),1),torch.cat((x[:,:1280],x[:,2560:3840]),1)
 def normalize_from(self,x):
  phone,reading=self.inputs(x);self.phone.normalize_from(phone);self.reading.normalize_from(reading)
 def forward(self,x):
  phone,reading=self.inputs(x);return torch.cat((self.phone(phone),self.reading(reading)),1)
class Comparison(nn.Module):
 def __init__(self):super().__init__();self.prior=FrozenV13();self.shared=SharedVisibility();self.regional=RegionalVisibility()
 def forward(self,images,details):
  x,p=self.prior.feature_outputs(images,details);return torch.cat((p,self.shared(x),self.regional(x)),1)
