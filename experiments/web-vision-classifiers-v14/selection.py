"""Protect each prior correct behavior and observability decision."""
from common import *
def choose(candidates,vold,rold,vbehavior,rbehavior,valid,replay):
 vy,vm=targets(valid,True);ry,rm=targets(replay,True);by,bm=targets(valid);bry,brm=targets(replay);new=np.array([s['cohort']=='v14-validation' for s in valid]);result={}
 for k,j in enumerate(GATE_AXES):
  vo=vold[:,j]>=0;ro=rold[:,j]>=0;choices=[]
  for name,c in [('old',None),*candidates.items()]:
   for mode in (('old',) if name=='old' else ('new','and','or')):
    for t in ((.5,) if name=='old' else (.000001,.0001,.001,.005,.01,.025,.05,.1,.2,.3,.5,.7,.9)):
     cut=math.log(t/(1-t));vs=vold[:,j] if c is None else np.array(c['validation'],np.float32)[:,k]-cut;rs=rold[:,j] if c is None else np.array(c['replay'],np.float32)[:,k]-cut
     va=combine(vo,vs>=0,mode);ra=combine(ro,rs>=0,mode)
     lost=int((vm[:,j]&(vo==(vy[:,j]==1))&(va!=(vy[:,j]==1))).sum()+(rm[:,j]&(ro==(ry[:,j]==1))&(ra!=(ry[:,j]==1))).sum())
     behavior_lost=int((bm[:,j]&vo&(vbehavior[:,j]==(by[:,j]==1))&~va).sum()+(brm[:,j]&ro&(rbehavior[:,j]==(bry[:,j]==1))&~ra).sum())
     new_hold=int((bm[:,j]&vo&~va).sum()+(brm[:,j]&ro&~ra).sum())
     errors={'newValidation':int((vm[:,j]&new&(va!=(vy[:,j]==1))).sum()),'validation':int((vm[:,j]&(va!=(vy[:,j]==1))).sum()),'replay':int((rm[:,j]&(ra!=(ry[:,j]==1))).sum())}
     def margin(f,o):return o if mode=='old' else f if mode=='new' else np.minimum(f,o) if mode=='and' else np.maximum(f,o)
     vmargin=margin(vs,vold[:,j]);rmargin=margin(rs,rold[:,j]);minimum=float(np.concatenate((vmargin[vm[:,j]]*(2*vy[vm[:,j],j]-1),rmargin[rm[:,j]]*(2*ry[rm[:,j],j]-1))).min())
     rank=(errors['replay'],errors['newValidation'],errors['validation'],-minimum,('old','shared','regional').index(name),('old','new','and','or').index(mode),t)
     choices.append({'candidate':name,'mode':mode,'threshold':t,'protectedVisibilityLost':lost,'protectedBehaviorLost':behavior_lost,'newKnownAbstained':new_hold,'errors':errors,'minimumMargin':minimum,'rank':rank,'eligible':lost==behavior_lost==new_hold==0})
  result[AXES[j]]={**min((c for c in choices if c['eligible']),key=lambda c:c['rank']),'choices':choices}
 return result
