"""Selection may use explicitly exposed compatibility data, never fresh test."""
from common import *
LEGACY=('new-test48','previous-v6-96','prior-v5-test','prior-v4-test')

def target_arrays(samples,visibility=False):
 y=[];mask=[]
 for s in samples:
  values=s['observable'] if visibility else s['labels']
  y.append([float(values[a] is True if visibility else values[a]=='yes') for a in AXES])
  mask.append([values[a] is not None if visibility else values[a] in ('yes','no') for a in AXES])
 return np.asarray(y),np.asarray(mask,dtype=bool)

def reading_prediction(original,reader,low,high):
 if not 0<=low<high<=1:raise ValueError('Invalid reading correction thresholds')
 original=np.asarray(original);reader=np.asarray(reader)
 if not np.isfinite(original).all() or not np.isfinite(reader).all():raise ValueError('Non-finite reading logits')
 answer=original>=0
 if high<1:answer=np.where(reader>=math.log(high/(1-high)),True,answer)
 if low>0:answer=np.where(reader<=math.log(low/(1-low)),False,answer)
 return answer

def protected_losses(pred,original,y,mask):
 was_correct=mask&((original>=0)==(y==1))
 return int((was_correct&(pred!=(y==1))).sum())

def correct(pred,y,mask):return int((mask&(pred==(y==1))).sum())

def select_reader(candidates,original,compat_original,valid,compat):
 vy,vm=target_arrays(valid);cy,cm=target_arrays(compat);j=3
 lv=np.asarray([s['cohort']=='legacy-validation' for s in valid]);lc=np.asarray([s['cohort'] in LEGACY for s in compat])
 nv=np.asarray([s['cohort']=='v10-validation' for s in valid]);cc=~lc;choices=[]
 for candidate in candidates:
  for low in (0.,.001,.01,.05,.1,.2):
   for high in (.5,.7,.85,.95,.99,.999,1.):
    vp=reading_prediction(original[:,j],candidate['validationLogits'],low,high)
    cp=reading_prediction(compat_original[:,j],candidate['compatibilityLogits'],low,high)
    losses=protected_losses(vp,original[:,j],vy[:,j],vm[:,j]&lv)+protected_losses(cp,compat_original[:,j],cy[:,j],cm[:,j]&lc)
    counts={'newValidation':correct(vp,vy[:,j],vm[:,j]&nv),'allValidation':correct(vp,vy[:,j],vm[:,j]),
      'exposed128':correct(cp,cy[:,j],cm[:,j]&cc),'legacy264':correct(cp,cy[:,j],cm[:,j]&lc)}
    known_new=vm[:,j]&nv;mistakes=int((known_new&(vp!=(vy[:,j]==1))).sum())
    changes=int((vp!=(original[:,j]>=0)).sum()+(cp!=(compat_original[:,j]>=0)).sum())
    rank=(-counts['newValidation'],-counts['allValidation'],-counts['exposed128'],-counts['legacy264'],mistakes,candidate['validationBCE'],changes,-candidate['lambda'])
    choices.append({'candidate':candidate['name'],'low':low,'high':high,'protectedCorrectLost':losses,'counts':counts,'changes':changes,'rank':rank,'eligible':losses==0})
 best=min((x for x in choices if x['eligible']),key=lambda x:x['rank'])
 return {**best,'choices':choices}

def select_other_axes(v7,v9,c7,c9,valid,compat):
 vy,vm=target_arrays(valid);cy,cm=target_arrays(compat)
 lv=np.asarray([s['cohort']=='legacy-validation' for s in valid]);lc=np.asarray([s['cohort'] in LEGACY for s in compat]);result={}
 for j,a in enumerate(AXES):
  if j==3:continue
  choices=[]
  for alpha in (0.,.125,.25,.5,.75,1.):
   vp=(v7[:,j]*(1-alpha)+v9[:,j]*alpha)>=0;cp=(c7[:,j]*(1-alpha)+c9[:,j]*alpha)>=0
   losses=protected_losses(vp,v7[:,j],vy[:,j],vm[:,j]&lv)+protected_losses(cp,c7[:,j],cy[:,j],cm[:,j]&lc)
   counts={'allValidation':correct(vp,vy[:,j],vm[:,j]),'exposed128':correct(cp,cy[:,j],cm[:,j]&~lc),'legacy264':correct(cp,cy[:,j],cm[:,j]&lc)}
   choices.append({'alpha':alpha,'protectedCorrectLost':losses,'counts':counts,'eligible':losses==0,
                   'rank':(-counts['allValidation'],-counts['exposed128'],-counts['legacy264'],alpha)})
  result[a]={**min((x for x in choices if x['eligible']),key=lambda x:x['rank']),'choices':choices}
 return result

def select_gate(vlogits,clogits,valid,compat):
 vy,vm=target_arrays(valid,True);cy,cm=target_arrays(compat,True);_,known=target_arrays(compat)
 legacy=np.asarray([s['cohort'] in LEGACY for s in compat]);result={}
 for j,a in enumerate(AXES):
  obs=vm[:,j]&(vy[:,j]==1);unobs=vm[:,j]&(vy[:,j]==0)
  co=cm[:,j]&(cy[:,j]==1)&~legacy;cu=cm[:,j]&(cy[:,j]==0)&~legacy;oldknown=known[:,j]&legacy
  assert all(m.any() for m in (obs,unobs,co,cu,oldknown))
  choices=[]
  for threshold in (.000001,.0001,.001,.005,.01,.025,.05,.1,.2,.3,.5,.7):
   cut=math.log(threshold/(1-threshold));va=vlogits[:,j]>=cut;ca=clogits[:,j]>=cut
   hold=int((~ca&oldknown).sum());coverage=float(va[obs].mean());cCoverage=float(ca[co].mean())
   reject=float((~va[unobs]).mean());cReject=float((~ca[cu]).mean())
   deficit=max(0,.99-coverage,.99-cCoverage,.95-reject,.95-cReject)
   positive=np.concatenate((vlogits[obs,j],clogits[co|oldknown,j]));negative=np.concatenate((vlogits[unobs,j],clogits[cu,j]))
   margin=float(min((positive-cut).min(),(cut-negative).min()))
   choices.append({'threshold':threshold,'legacyKnownAbstained':hold,'validationCoverage':coverage,'exposedCoverage':cCoverage,
      'validationRejectRate':reject,'exposedRejectRate':cReject,'minimumLogitMargin':margin,'maxDeficit':deficit,'goalMet':hold==0 and deficit==0})
  eligible=[x for x in choices if x['goalMet']]
  if eligible:best=min(eligible,key=lambda x:(-min(x['validationRejectRate'],x['exposedRejectRate']),-min(x['validationCoverage'],x['exposedCoverage']),-x['minimumLogitMargin'],x['threshold']))
  else:best=min(choices,key=lambda x:(x['legacyKnownAbstained'],x['maxDeficit'],-min(x['validationRejectRate'],x['exposedRejectRate']),-min(x['validationCoverage'],x['exposedCoverage']),x['threshold']))
  result[a]={**best,'choices':choices}
 return result
