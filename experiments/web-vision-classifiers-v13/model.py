"""Preserve v10 weights and expose spatial pooling without another encoder pass."""
import copy
from common import *

def old_head(base):return nn.Sequential(copy.deepcopy(base.baseline.head[0]),nn.ReLU(),nn.Linear(128,5))

class FrozenV9(nn.Module):
 def __init__(self):
  super().__init__();self.base=load_v7();self.head=old_head(self.base);self.gate=nn.Linear(1280,5)
  self.v8head=old_head(self.base);self.v8gate=nn.Linear(1280,5);self.register_buffer('alpha',torch.ones(5))
 def full_outputs(self,z,original):
  return torch.cat((original,self.v8head(z),self.v8gate(z),(1-self.alpha)*original+self.alpha*self.head(z),self.gate(z)),1)

class OldReader(nn.Module):
 def __init__(self):super().__init__();self.layers=nn.Sequential(nn.Linear(2560,128),nn.ReLU(),nn.Linear(128,1))
 def forward(self,x):return self.layers(x)

class OldVisibility(nn.Module):
 def __init__(self):
  super().__init__();self.register_buffer('mean',torch.zeros(2560));self.register_buffer('scale',torch.ones(2560));self.layers=nn.Sequential(nn.Linear(2560,64),nn.ReLU(),nn.Linear(64,5))
 def forward(self,x):return self.layers((x-self.mean)/self.scale)

class FrozenV10(nn.Module):
 def __init__(self):
  super().__init__();self.previous=FrozenV9();self.reader=OldReader();self.visibility=OldVisibility()
  selection=read(V10/'training/run1/selection.json');assert sha(selection['checkpoint']['path'])==selection['checkpoint']['sha256']
  self.load_state_dict(torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)['state_dict'])
  self.eval().requires_grad_(False)
 def feature_outputs(self,images,details):
  old=self.previous;b=old.base.baseline
  spatial=b.encoder.forward_features(images)
  z=(b.encoder.forward_head(spatial)-b.feature_mean)/b.feature_scale
  hidden=b.head[1](b.head[0](z));y=torch.cat((b.head[2](hidden),old.base.desk(hidden)),1)
  rz,ry=v7_features(old.base,details)
  top=(spatial[:,:,:4,:].mean((2,3))-b.feature_mean)/b.feature_scale
  bottom=(spatial[:,:,3:,:].mean((2,3))-b.feature_mean)/b.feature_scale
  both=torch.cat((z,rz),1)
  logits=torch.cat((old.full_outputs(z,y),ry,old.v8head(rz),old.v8gate(rz),self.reader(both),self.visibility(both)),1)
  return torch.cat((both,top,bottom),1),logits

class SpatialHead(nn.Module):
 def __init__(self,outputs,residual=False):
  super().__init__();self.register_buffer('mean',torch.zeros(5120));self.register_buffer('scale',torch.ones(5120))
  self.layers=nn.Sequential(nn.Linear(5120,64),nn.ReLU(),nn.Linear(64,outputs))
  if residual:
   nn.init.zeros_(self.layers[2].weight);nn.init.zeros_(self.layers[2].bias)
 def forward(self,x):return self.layers((x-self.mean)/self.scale)

class FrozenV11(nn.Module):
 def __init__(self):
  super().__init__();self.prior=FrozenV10();self.reader=SpatialHead(2,True);self.rest=SpatialHead(2,True);self.visibility=SpatialHead(5)
  selection=read(V11/'training/run1/selection.json');assert sha(selection['checkpoint']['path'])==selection['checkpoint']['sha256']
  self.load_state_dict(torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)['state_dict']);self.eval().requires_grad_(False)
 def feature_outputs(self,images,details):
  x,p=self.prior.feature_outputs(images,details)
  return x,torch.cat((p,self.reader(x)[:,:1],self.rest(x)[:,1:2],self.visibility(x)),1)

class FrozenV12(nn.Module):
 def __init__(self):
  super().__init__();self.prior=FrozenV11();self.desk=SpatialHead(1,True);self.visibility=SpatialHead(2)
  selection=read(V12/'training/run1/selection.json');assert sha(selection['checkpoint']['path'])==selection['checkpoint']['sha256']
  self.load_state_dict(torch.load(selection['checkpoint']['path'],map_location='cpu',weights_only=True)['state_dict']);self.eval().requires_grad_(False)
 def feature_outputs(self,images,details):
  x,p=self.prior.feature_outputs(images,details)
  return x,torch.cat((p,self.desk(x),self.visibility(x)),1)

class VisibilityHead(nn.Module):
 def __init__(self,inputs,width,outputs):
  super().__init__();self.register_buffer('mean',torch.zeros(inputs));self.register_buffer('scale',torch.ones(inputs));self.layers=nn.Sequential(nn.Linear(inputs,width),nn.ReLU(),nn.Linear(width,outputs))
 def normalize_from(self,x):
  self.mean.copy_(x.mean(0));self.scale.copy_(x.std(0,unbiased=False).clamp_min(.001))
 def forward(self,x):return self.layers((x-self.mean)/self.scale)
class SharedVisibility(nn.Module):
 def __init__(self):super().__init__();self.all=VisibilityHead(5120,64,3)
 def normalize_from(self,x):self.all.normalize_from(x)
 def forward(self,x):return self.all(x)
class RegionalVisibility(nn.Module):
 def __init__(self):super().__init__();self.head=VisibilityHead(2560,32,1);self.hands=VisibilityHead(3840,64,2)
 def inputs(self,x):return torch.cat((x[:,:1280],x[:,2560:3840]),1),torch.cat((x[:,:2560],x[:,3840:]),1)
 def normalize_from(self,x):
  h,a=self.inputs(x);self.head.normalize_from(h);self.hands.normalize_from(a)
 def forward(self,x):
  h,a=self.inputs(x);return torch.cat((self.head(h),self.hands(a)),1)
class Comparison(nn.Module):
 def __init__(self):super().__init__();self.prior=FrozenV12();self.shared=SharedVisibility();self.regional=RegionalVisibility()
 def forward(self,images,details):
  x,p=self.prior.feature_outputs(images,details);return torch.cat((p,self.shared(x),self.regional(x)),1)
