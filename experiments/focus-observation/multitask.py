"""Development ablation of auxiliary supervision, with no change to model A.

Auxiliary labels enter the loss only, never inference features. Each OOF model
sees only its fitting groups' labels. Auxiliary probabilities are uncalibrated
internal features, not publishable head/gaze observations.
"""
from __future__ import annotations

import argparse
import copy
from datetime import datetime, timezone
from pathlib import Path
import time

import numpy as np
import torch
from torch import nn
from torch.nn import functional as F

from auxiliary import FIELDS, label_vectors
from calibration import apply_factorized, fit_factorized
from features import read, sha, verify_unchanged, write
from train import (CLASSES, SPLITS, choose_threshold, fit_head, group_folds,
                   legacy_encoding, load_data, metrics, predictions, probability,
                   save_model, seed_all, select_development_variant)


class MultitaskHead(nn.Module):
    def __init__(self, inputs, hidden=64):
        super().__init__()
        self.register_buffer('mean', torch.zeros(inputs))
        self.register_buffer('scale', torch.ones(inputs))
        self.shared = nn.Sequential(nn.Linear(inputs, hidden), nn.ReLU())
        self.fields = nn.ModuleList([nn.Linear(hidden, len(c)) for c in FIELDS.values()])
        self.study = nn.Linear(hidden + sum(map(len, FIELDS.values())), 3)

    def normalize_from(self, x):
        self.mean.copy_(x.mean(0))
        self.scale.copy_(x.std(0, unbiased=False).clamp_min(.1))

    def outputs(self, x):
        h = self.shared(((x-self.mean)/self.scale).clamp(-8, 8))
        logits = {name: layer(h) for name, layer in zip(FIELDS, self.fields)}
        p = {name: torch.softmax(v, 1) for name, v in logits.items()}
        # A missing eye/face prediction must not become a known gaze feature.
        face = p['visibility.face'].argmax(1) == 0
        eyes = p['visibility.eyes'].argmax(1) == 0
        for name in ('head.yaw', 'head.pitch', 'gaze'):
            allowed = face & eyes if name == 'gaze' else face
            unknown = torch.zeros_like(p[name]); unknown[:, -1] = 1.
            p[name] = torch.where(allowed[:, None], p[name], unknown)
        study = self.study(torch.cat([h, *p.values()], 1))
        return study, logits, p

    def forward(self, x):
        return self.outputs(x)[0]


def auxiliary_loss(logits, labels):
    losses = []
    for field, output in logits.items():
        truth = labels[field]
        valid = truth >= 0
        if valid.any():
            losses.append(F.cross_entropy(output[valid], truth[valid]))
    # No reviewed annotation is not an unknown ground truth.
    return torch.stack(losses).mean() if losses else next(iter(logits.values())).sum()*0.


def fit(x, y, aux, vx, vy, weight, epochs, seed):
    seed_all(seed)
    model = MultitaskHead(x.shape[1])
    model.normalize_from(x)
    optimizer = torch.optim.AdamW(model.parameters(), lr=.002, weight_decay=.03)
    best, state, best_epoch, history = float('inf'), None, 0, []
    for epoch in range(epochs+1):
        if epoch:
            optimizer.zero_grad()
            study, fields, _ = model.outputs(x)
            loss = F.cross_entropy(study, y) + weight*auxiliary_loss(fields, aux)
            loss.backward()
            nn.utils.clip_grad_norm_(model.parameters(), 2.)
            optimizer.step()
        with torch.no_grad():
            value = float(F.cross_entropy(model(vx), vy))
        history.append({'epoch': epoch, 'selectionStudyNll': value})
        if value < best-1e-6:
            best, state, best_epoch = value, copy.deepcopy(model.state_dict()), epoch
        if epoch-best_epoch >= 80:
            break
    model.load_state_dict(state)
    return model.eval(), {'selectedEpoch': best_epoch, 'epochsRun': len(history)-1,
                         'selectionStudyNll': best, 'history': history}


def assess(logits, y, rows, ids, variant):
    cal, valid = ids['calibration'], ids['model-selection']
    raw = probability(logits)
    fit_info = fit_factorized(raw[cal], y[cal].numpy(), [rows[i]['componentId'] for i in cal])
    corrected = apply_factorized(raw, fit_info)
    threshold, gate = choose_threshold(corrected[cal], y[cal].numpy())
    raw_threshold, _ = choose_threshold(raw[cal], y[cal].numpy())
    nll = float(-np.log(np.clip(corrected[valid][np.arange(len(valid)), y[valid].numpy()], 1e-12, 1.)).mean())
    report = {'calibrationMode': 'factorized', 'calibration': fit_info,
              'threshold': threshold, 'gate': gate, 'selectionNll': nll,
              'splitMetrics': {s: {'raw': metrics(raw[ix], y[ix].numpy(), raw_threshold),
                                  'calibrated': metrics(corrected[ix], y[ix].numpy(), threshold)}
                               for s, ix in ids.items()}}
    predicted = predictions(corrected, threshold)
    output = [{'sampleId': r['sampleId'], 'componentId': r['componentId'], 'split': r['split'],
               'truth': r['study_visual_support'], 'variant': variant,
               'rawProbabilities': raw[i].tolist(), 'calibratedProbabilities': corrected[i].tolist(),
               'prediction': CLASSES[predicted[i]],
               'q': None if predicted[i] == 2 else float(corrected[i, 1]/corrected[i, :2].sum())}
              for i, r in enumerate(rows)]
    return report, output


def run(args):
    start = time.monotonic()
    args.out.mkdir(parents=True, exist_ok=False)
    x, y, rows = load_data(args.labels, args.inventory, args.cache)
    auxiliary = {k: torch.from_numpy(v) for k, v in label_vectors(rows).items()}
    ids = {s: [i for i, r in enumerate(rows) if r['split'] == s] for s in SPLITS}
    train, valid, cal = (ids[s] for s in SPLITS)
    sources = {str(p.resolve()): sha(p) for p in [args.labels, args.inventory,
               args.cache/'index.json', args.cache/'features.npy', args.cache/'a-logits.npy',
               *[Path(__file__).with_name(n) for n in ('multitask.py', 'train.py', 'auxiliary.py', 'calibration.py', 'features.py')]]}
    plan = {'sources': sources, 'auxiliaryWeight': args.aux_weight, 'hidden': 64, 'seed': args.seed,
            'epochs': args.epochs, 'threads': 1, 'folds': 3, 'classWeighting': 'none',
            'auxiliaryClasses': FIELDS, 'splitSampleIds': {s: [rows[i]['sampleId'] for i in ix] for s, ix in ids.items()},
            'auxiliaryTrainingCounts': {f: int((v[train] >= 0).sum()) for f, v in auxiliary.items()},
            'selection': 'Study NLL only; no auxiliary selection/calibration labels in fitting loss.',
            'inference': 'Image features and predicted auxiliary probabilities only; ground truth never supplied.',
            'operationalReady': False, 'independentFinalTest': False}
    write(args.out/'pre-fit.json', plan)
    def fit_rows(ix, seed):
        return fit(x[ix], y[ix], {f: v[ix] for f, v in auxiliary.items()},
                   x[valid], y[valid], args.aux_weight, args.epochs, seed)
    model, history = fit_rows(train, args.seed)
    torch.save({'modelKind': 'focus-multitask-v1', 'inputs': x.shape[1], 'hidden': 64,
                'auxiliaryWeight': args.aux_weight, 'state_dict': model.state_dict(),
                'auxiliaryClasses': FIELDS, 'classes': CLASSES, 'seed': args.seed,
                'trainingSampleIds': [rows[i]['sampleId'] for i in train]}, args.out/'b.pt')
    write(args.out/'b-history.json', history)
    with torch.no_grad():
        b_logits = model(x)
    oof = torch.empty((len(rows), 3)); proof = []
    for number, held in enumerate(group_folds(rows, train, 3)):
        ix = [i for i in train if i not in set(held)]
        fold, info = fit_rows(ix, args.seed+number+1)
        with torch.no_grad():
            oof[held] = fold(x[held])
        proof.append({'fold': number, 'fitSampleIds': [rows[i]['sampleId'] for i in ix],
                      'heldSampleIds': [rows[i]['sampleId'] for i in held],
                      'selectedEpoch': info['selectedEpoch'],
                      'auxiliaryTrainingCounts': {f: int((v[ix] >= 0).sum()) for f, v in auxiliary.items()}})
    a = legacy_encoding(rows)
    inference_x = torch.cat((torch.softmax(b_logits, 1), a), 1)
    fitting_x = inference_x.clone(); fitting_x[train, :3] = torch.softmax(oof[train], 1)
    fusion, info = fit_head(fitting_x[train], y[train], fitting_x[valid], y[valid],
                            0, args.epochs, args.seed, class_weighting='none')
    info['seed'] = args.seed
    save_model(args.out/'fusion.pt', fusion, info, [rows[i] for i in train])
    write(args.out/'fusion-history.json', info); write(args.out/'fusion-proof.json', {'folds': proof})
    with torch.no_grad():
        all_logits = {'b': b_logits, 'a+b': fusion(inference_x)}
    reports, output = {}, []
    for name, logits in all_logits.items():
        reports[name], result_rows = assess(logits, y, rows, ids, name)
        output.extend(result_rows)
    nll = {n: float(F.cross_entropy(v[valid], y[valid])) for n, v in all_logits.items()}
    selection = select_development_variant(reports, nll)
    verify_unchanged(sources)
    verify_unchanged(read(args.cache/'before.json')['sources'])
    write(args.out/'predictions.json', {'rows': output, 'classes': CLASSES})
    write(args.out/'result.json', {'completedAtUtc': datetime.now(timezone.utc).isoformat(),
          **selection, 'variants': reports, 'seconds': time.monotonic()-start,
          'existingModelSourcesUnchanged': True, 'operationalReady': False, 'independentFinalTest': False,
          'limitations': ['Synthetic agent labels; no actual-use independent test.',
                         'Auxiliary probabilities are internal uncalibrated features, not approved gaze/head outputs.',
                         'Separate multitask checkpoint needs its own export and browser validation.']})
    print({'out': str(args.out), 'weight': args.aux_weight, 'selectedVariant': selection['selectedVariant']})


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    for field in ('labels', 'inventory', 'cache', 'out'):
        p.add_argument('--'+field, type=Path, required=True)
    p.add_argument('--aux-weight', type=float, required=True)
    p.add_argument('--epochs', type=int, default=400)
    p.add_argument('--seed', type=int, default=20261102)
    a = p.parse_args()
    if not np.isfinite(a.aux_weight) or a.aux_weight < 0 or a.epochs < 1:
        p.error('Nonnegative finite auxiliary weight and positive epochs required')
    torch.set_num_threads(1); torch.set_num_interop_threads(1)
    run(a)
