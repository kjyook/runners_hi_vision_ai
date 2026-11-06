"""Use labeled, exposed compatibility only after fitting; fresh test is absent."""
from common import *

def lost(pred,base,y,m):return int((m&((base>=0)==(y==1))&(pred!=(y==1))).sum())
def count(pred,y,m):return int((m&(pred==(y==1))).sum())

def choose_behavior(candidates,vbase,cbase,valid,compat):
 vy,vm=targets(valid);cy,cm=targets(compat);new=np.array([s['cohort']=='v11-validation' for s in valid]);result={}
 for j,k in ((3,0),(4,1)):
  choices=[]
  for cand in candidates:
   vd=np.array(cand['validationDelta'],dtype=np.float32)[:,k];cd=np.array(cand['compatibilityDelta'],dtype=np.float32)[:,k]
   for alpha in (0.,.125,.25,.5,.75,1.):
    v=vbase[:,j]+np.float32(alpha)*vd;c=cbase[:,j]+np.float32(alpha)*cd
    losses=lost(v>=0,vbase[:,j],vy[:,j],vm[:,j])+lost(c>=0,cbase[:,j],cy[:,j],cm[:,j])
    counts={'newValidation':count(v>=0,vy[:,j],vm[:,j]&new),'validation':count(v>=0,vy[:,j],vm[:,j]),'compatibility':count(c>=0,cy[:,j],cm[:,j])}
    bce=float(np.mean(np.logaddexp(0,v[vm[:,j]])-vy[vm[:,j],j]*v[vm[:,j]]))
    rank=(-counts['newValidation'],-counts['validation'],-counts['compatibility'],bce,alpha,-cand['lambda'])
    choices.append({'candidate':cand['name'],'alpha':alpha,'protectedCorrectLost':losses,'counts':counts,'validationBCE':bce,'rank':rank,'eligible':losses==0})
  result[AXES[j]]={**min((x for x in choices if x['eligible']),key=lambda x:x['rank']),'choices':choices}
 return result

def choose_gate(vnew,cnew,vold,cold,valid,compat,p10):
 vy,vm=targets(valid,True);cy,cm=targets(compat,True);_,known=targets(compat)
 new=np.array([s['cohort']=='v11-validation' for s in valid]);result={}
 for j,a in enumerate(AXES):
  oldcut=math.log(p10['gateThresholds'][a]/(1-p10['gateThresholds'][a]))
  vo=vold[:,j]-oldcut;co=cold[:,j]-oldcut
  vp=vo>=0;cp=co>=0;choices=[]
  for mode in ('old','new','and'):
   thresholds=(.5,) if mode=='old' else (.000001,.0001,.001,.005,.01,.025,.05,.1,.2,.3,.5,.7,.9)
   for threshold in thresholds:
    cut=math.log(threshold/(1-threshold));vn=vnew[:,j]-cut;cn=cnew[:,j]-cut
    vs=vo if mode=='old' else vn if mode=='new' else np.minimum(vo,vn)
    cs=co if mode=='old' else cn if mode=='new' else np.minimum(co,cn)
    va=vs>=0;ca=cs>=0
    loss=lost(va,vo,vy[:,j],vm[:,j])+lost(ca,co,cy[:,j],cm[:,j])
    hold=int((known[:,j]&~ca).sum())
    errors={'newValidation':int((vm[:,j]&new&(va!=(vy[:,j]==1))).sum()),'validation':int((vm[:,j]&(va!=(vy[:,j]==1))).sum()),'compatibility':int((cm[:,j]&(ca!=(cy[:,j]==1))).sum())}
    margins=np.concatenate((vs[vm[:,j]]*(2*vy[vm[:,j],j]-1),cs[cm[:,j]]*(2*cy[cm[:,j],j]-1)))
    margin=float(margins.min());rank=(errors['newValidation'],errors['validation'],errors['compatibility'],-margin,('old','new','and').index(mode),threshold)
    choices.append({'mode':mode,'threshold':threshold,'protectedVisibilityLost':loss,'compatibilityKnownAbstained':hold,'errors':errors,'minimumMargin':margin,'rank':rank,'eligible':loss==0 and hold==0})
  result[a]={**min((x for x in choices if x['eligible']),key=lambda x:x['rank']),'choices':choices}
 return result
