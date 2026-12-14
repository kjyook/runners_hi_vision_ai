"""Explicit replay repair priority with per-item non-regression constraints."""
from common import *
def lost(pred,base,y,m):return int((m&(base==(y==1))&(pred!=(y==1))).sum())
def correct(pred,y,m):return int((m&(pred==(y==1))).sum())
def choose_desk(candidates,vbase,rbase,valid,replay):
 vy,vm=targets(valid);ry,rm=targets(replay);new=np.array([s['cohort']=='v12-validation' for s in valid]);choices=[]
 for c in candidates:
  vd=np.array(c['validationDelta'],np.float32).reshape(-1);rd=np.array(c['replayDelta'],np.float32).reshape(-1)
  for alpha in (0.,.125,.25,.5,.75,1.):
   v=vbase[:,4]+np.float32(alpha)*vd;r=rbase[:,4]+np.float32(alpha)*rd
   loss=lost(v>=0,vbase[:,4]>=0,vy[:,4],vm[:,4])+lost(r>=0,rbase[:,4]>=0,ry[:,4],rm[:,4])
   counts={'newValidation':correct(v>=0,vy[:,4],vm[:,4]&new),'validation':correct(v>=0,vy[:,4],vm[:,4]),'replay':correct(r>=0,ry[:,4],rm[:,4])}
   bce=float(np.mean(np.logaddexp(0,v[vm[:,4]])-vy[vm[:,4],4]*v[vm[:,4]]));rank=(-counts['replay'],-counts['newValidation'],-counts['validation'],bce,alpha,-c['lambda'])
   choices.append({'candidate':c['name'],'alpha':alpha,'protectedCorrectLost':loss,'counts':counts,'validationBCE':bce,'rank':rank,'eligible':loss==0})
 return {**min((c for c in choices if c['eligible']),key=lambda c:c['rank']),'choices':choices}
def choose_gate(vnew,rnew,vold,rold,valid,replay):
 vy,vm=targets(valid,True);ry,rm=targets(replay,True);_,known=targets(replay);new=np.array([s['cohort']=='v12-validation' for s in valid]);result={}
 for k,j in enumerate((2,4)):
  choices=[];vo=vold[:,j]>=0;ro=rold[:,j]>=0
  for mode in ('old','new','and'):
   thresholds=(.5,) if mode=='old' else (.000001,.0001,.001,.005,.01,.025,.05,.1,.2,.3,.5,.7,.9)
   for t in thresholds:
    cut=math.log(t/(1-t));vs=vnew[:,k]-cut;rs=rnew[:,k]-cut
    va=vo if mode=='old' else vs>=0 if mode=='new' else vo&(vs>=0)
    ra=ro if mode=='old' else rs>=0 if mode=='new' else ro&(rs>=0)
    loss=lost(va,vo,vy[:,j],vm[:,j])+lost(ra,ro,ry[:,j],rm[:,j]);hold=int((known[:,j]&~ra).sum())
    errors={'newValidation':int((vm[:,j]&new&(va!=(vy[:,j]==1))).sum()),'validation':int((vm[:,j]&(va!=(vy[:,j]==1))).sum()),'replay':int((rm[:,j]&(ra!=(ry[:,j]==1))).sum())}
    vmarg=vold[:,j] if mode=='old' else np.minimum(vs,vold[:,j]) if mode=='and' else vs
    rmarg=rold[:,j] if mode=='old' else np.minimum(rs,rold[:,j]) if mode=='and' else rs
    margin=float(np.concatenate((vmarg[vm[:,j]]*(2*vy[vm[:,j],j]-1),rmarg[rm[:,j]]*(2*ry[rm[:,j],j]-1))).min())
    rank=(errors['replay'],errors['newValidation'],errors['validation'],-margin,('old','new','and').index(mode),t)
    choices.append({'mode':mode,'threshold':t,'protectedVisibilityLost':loss,'replayKnownAbstained':hold,'errors':errors,'minimumMargin':margin,'rank':rank,'eligible':loss==0 and hold==0})
  result[AXES[j]]={**min((c for c in choices if c['eligible']),key=lambda c:c['rank']),'choices':choices}
 return result
