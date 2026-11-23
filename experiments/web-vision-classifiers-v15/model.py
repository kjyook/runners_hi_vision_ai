"""Reuse the same two encoder passes and add left/right lower spatial pooling."""
from common import *
spec=importlib.util.spec_from_file_location('v15_previous_model',ROOT/'experiments/web-vision-classifiers-v14/model.py')
prior_model=importlib.util.module_from_spec(spec);spec.loader.exec_module(prior_model)
VisibilityHead=prior_model.VisibilityHead
class FrozenV14(prior_model.Comparison):
 def __init__(self):
  super().__init__();s=read(V14/'training/run1/selection.json');assert sha(s['checkpoint']['path'])==s['checkpoint']['sha256']
  self.load_state_dict(torch.load(s['checkpoint']['path'],map_location='cpu',weights_only=True)['state_dict']);self.eval().requires_grad_(False)
 def feature_outputs(self,images,details):
  v13=self.prior;v12=v13.prior;v11=v12.prior;v10=v11.prior;old=v10.previous;b=old.base.baseline
  spatial=b.encoder.forward_features(images);z=(b.encoder.forward_head(spatial)-b.feature_mean)/b.feature_scale
  hidden=b.head[1](b.head[0](z));y=torch.cat((b.head[2](hidden),old.base.desk(hidden)),1);rz,ry=v7_features(old.base,details)
  def pooled(p):return (p.mean((2,3))-b.feature_mean)/b.feature_scale
  both=torch.cat((z,rz),1);x=torch.cat((both,pooled(spatial[:,:,:4,:]),pooled(spatial[:,:,3:,:])),1)
  p=torch.cat((old.full_outputs(z,y),ry,old.v8head(rz),old.v8gate(rz),v10.reader(both),v10.visibility(both)),1)
  p=torch.cat((p,v11.reader(x)[:,:1],v11.rest(x)[:,1:2],v11.visibility(x)),1)
  p=torch.cat((p,v12.desk(x),v12.visibility(x)),1);p=torch.cat((p,v13.shared(x),v13.regional(x)),1);p=torch.cat((p,self.shared(x),self.regional(x)),1)
  return torch.cat((x,pooled(spatial[:,:,3:,:4]),pooled(spatial[:,:,3:,3:])),1),p
class FeatureHead(VisibilityHead):
 def __init__(self,inputs,residual=False):
  super().__init__(inputs,64,1);self.inputs=inputs
  if residual:nn.init.zeros_(self.layers[-1].weight);nn.init.zeros_(self.layers[-1].bias)
 def normalize_from(self,x):super().normalize_from(x[:,:self.inputs])
 def forward(self,x):return super().forward(x[:,:self.inputs])
class Comparison(nn.Module):
 def __init__(self,phone_inputs=7680,reading_inputs=7680,prior=None):
  super().__init__();self.prior=FrozenV14() if prior is None else prior;self.phone=FeatureHead(phone_inputs);self.reading=FeatureHead(reading_inputs,True)
 def forward(self,images,details):
  x,p=self.prior.feature_outputs(images,details);return torch.cat((p,self.phone(x),self.reading(x)),1)
