"""Reject candidates that lose any previous correct validation/replay decision."""
from common import *
THRESHOLDS=(.000001,.0001,.001,.005,.01,.025,.05,.1,.2,.3,.5,.7,.9)
ALPHAS=(.1,.25,.5,1.,2.,4.)
def choose(candidates,raw,gate,valid,replay):
 samples=valid+replay;n=len(valid);rep=np.arange(len(samples))>=n;new=np.array([s['cohort']=='v15-validation' for s in samples]);by,bm=targets(samples);vy,vm=targets(samples,True);out={}
 for task,j in (('phone',2),('reading',3)):
  old_accepted=gate[:,j]>=0;old_value=raw[:,j]>=0;old_correct=bm[:,j]&old_accepted&(old_value==(by[:,j]==1));old_vis_correct=vm[:,j]&(old_accepted==(vy[:,j]==1));choices=[]
  for key,c in [('old',None),*candidates[task].items()]:
   residual=np.zeros(len(samples),np.float32) if c is None else np.asarray(c['validation']+c['replay'],np.float32).reshape(-1)
   settings=[('old',.5,0.)] if c is None else [(m,t,0.) for m in ('new','and') for t in THRESHOLDS] if task=='phone' else [('old',.5,a) for a in ALPHAS]
   for mode,t,alpha in settings:
    margin=gate[:,j].copy();values=old_value.copy()
    if task=='phone' and c is not None:
     fresh=residual-math.log(t/(1-t));margin=fresh if mode=='new' else np.minimum(margin,fresh)
    if task=='reading':margin=raw[:,j]+np.float32(alpha)*residual;values=margin>=0
    accepted=(margin>=0) if task=='phone' else old_accepted
    lost=int((old_correct&(~accepted|(values!=(by[:,j]==1)))).sum());vislost=int((old_vis_correct&(accepted!=(vy[:,j]==1))).sum());newhold=int((bm[:,j]&old_accepted&~accepted).sum())
    mask=vm[:,j] if task=='phone' else bm[:,j];bad=accepted!=(vy[:,j]==1) if task=='phone' else (~accepted|(values!=(by[:,j]==1)))
    errors={'replay':int((mask&rep&bad).sum()),'newValidation':int((mask&new&bad).sum()),'validation':int((mask&~rep&bad).sum())}
    truth=vy[:,j] if task=='phone' else by[:,j];minimum=float((margin[mask]*(2*truth[mask]-1)).min());kind='old' if c is None else c['kind'];epoch=0 if c is None else c['epoch']
    rank=(errors['replay'],errors['newValidation'],errors['validation'],-minimum,('old','shared','spatial').index(kind),epoch,t if task=='phone' else alpha)
    choices.append({'key':key,'candidate':kind,'epoch':epoch,'mode':mode,'threshold':t,'alpha':alpha,'protectedBehaviorLost':lost,'protectedVisibilityLost':vislost,'newKnownAbstained':newhold,'errors':errors,'minimumMargin':minimum,'eligible':lost==vislost==newhold==0,'rank':rank})
  out[task]={**min((c for c in choices if c['eligible']),key=lambda c:c['rank']),'choices':choices}
 return out
