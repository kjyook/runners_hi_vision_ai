"""Separate B-only low-rank update of DINO's last MLP output projection.

Cache the frozen MLP activation and final pre-normalization residual. This is
algebraically equivalent to W_fc2 + up @ down, with no gradients or writes to
the original encoder. The original A observations are never recomputed here.
"""
from __future__ import annotations

import argparse
import copy
from pathlib import Path
import time

import numpy as np
from PIL import Image
import torch
from torch import nn
from torch.nn import functional as F

import dino_features as dino
import dino_spatial as spatial
import encoder_features as enc
import train

KIND = 'dinov3-last-fc2-lora-v1'
CACHE_KIND = 'dinov3-last-fc2-frozen-input-v1'


def batch_vectors(tokens):
    if tokens.ndim != 4 or tokens.shape[1:] != (2, 261, 384):
        raise ValueError('Expected [photo, full/ROI, 261 tokens, 384 channels]')
    cls = F.normalize(tokens[:, :, 0], dim=-1)
    patches = tokens[:, :, 5:]
    mean = F.normalize(patches.mean(2), dim=-1)
    global_values = torch.cat((cls, mean), -1).flatten(1)
    cells = patches.reshape(-1, 2, 4, 4, 4, 4, 384).mean((3, 5))
    return torch.cat((global_values, F.normalize(cells, dim=-1).flatten(1)), 1)


class LastProjection(nn.Module):
    def __init__(self, head, norm_weight, norm_bias, norm_eps, gamma, rank=8):
        super().__init__()
        if rank < 1 or rank > 64:
            raise ValueError('Rank must be 1..64')
        self.rank, self.norm_eps = rank, float(norm_eps)
        self.head = copy.deepcopy(head)
        self.register_buffer('norm_weight', norm_weight.detach().clone())
        self.register_buffer('norm_bias', norm_bias.detach().clone())
        self.register_buffer('gamma', gamma.detach().clone())
        self.down = nn.Linear(1536, rank, bias=False)
        self.up = nn.Linear(rank, 384, bias=False)
        nn.init.normal_(self.down.weight, std=.01)
        nn.init.zeros_(self.up.weight)

    def vectors(self, base, activation):
        if (base.ndim != 4 or base.shape[1:] != (2, 261, 384)
                or activation.shape != (*base.shape[:-1], 1536)):
            raise ValueError('Incompatible cached tokens')
        z = base + self.gamma * self.up(self.down(activation))
        z = F.layer_norm(z, (384,), self.norm_weight, self.norm_bias, self.norm_eps)
        return batch_vectors(z)

    def forward(self, base, activation):
        return self.head(self.vectors(base, activation))


def capture(model, inputs):
    """Hooks are removed even if inference fails. No original parameter edits."""
    captured = {}
    def hook(name):
        def save(_module, args):
            captured[name] = args[0].detach().clone()
        return save
    handles = [model.blocks[-1].mlp.fc2.register_forward_pre_hook(hook('activation')),
               model.norm.register_forward_pre_hook(hook('base'))]
    try:
        with torch.inference_mode():
            result = model.forward_features(inputs)
        return captured['base'], captured['activation'], result
    finally:
        for h in handles:
            h.remove()


def parameters(model):
    block = model.blocks[-1]
    if (not isinstance(block.drop_path2, nn.Identity)
            or block.mlp.drop2.p != 0 or block.mlp.fc2.in_features != 1536
            or getattr(model, 'rope_mixed', False)):
        raise ValueError('Unsupported final projection contract')
    gamma = block.gamma_2.detach() if block.gamma_2 is not None else torch.ones(384)
    return {'norm_weight': model.norm.weight.detach(), 'norm_bias': model.norm.bias.detach(),
            'norm_eps': model.norm.eps, 'gamma': gamma}


def extract(args):
    started = time.monotonic()
    plan = enc.read(args.plan)
    enc.verify(plan['sources'])
    args.out.mkdir(parents=True, exist_ok=False)
    x, _, rows = train.load_data(args.labels, args.inventory, args.cache)
    if args.limit is not None:
        rows = rows[:args.limit]; x = x[:args.limit]
    model, sources, versions = dino.load_model()
    state_before = dino.state_hash(model)
    params = parameters(model)
    sources = enc._merge_sources(sources, {str(p.resolve()): enc.sha(p) for p in
        (args.plan, args.labels, args.inventory, args.cache/'index.json',
         args.cache/'features.npy', args.cache/'a-logits.npy', Path(__file__),
         Path(dino.__file__), Path(spatial.__file__), Path(train.__file__))})
    enc.write(args.out/'before.json', {'sources': sources, 'rows': len(rows),
        'frozenDinoState': state_before, 'independentFinalTest': False})
    shape = (len(rows), 2, 261)
    base = np.lib.format.open_memmap(args.out/'base.npy', mode='w+', dtype=np.float32, shape=(*shape, 384))
    hidden = np.lib.format.open_memmap(args.out/'activation.npy', mode='w+', dtype=np.float32, shape=(*shape, 1536))
    max_diff = 0.
    records = []
    for i, row in enumerate(rows):
        if enc.sha(row['path']) != row['sha256']:
            raise ValueError('Image identity changed')
        with Image.open(row['path']) as image:
            inputs, pixels = dino.prepare_image(image)
        pre, act, tokens = capture(model, inputs)
        if not torch.isfinite(pre).all() or not torch.isfinite(act).all():
            raise ValueError('Non-finite cached activation')
        with torch.no_grad():
            reconstructed = F.layer_norm(pre, (384,), params['norm_weight'], params['norm_bias'], params['norm_eps'])
            vec = batch_vectors(reconstructed[None])[0]
        if not torch.equal(reconstructed, tokens):
            raise ValueError('Cached final residual cannot reproduce original tokens')
        difference = float((vec-x[i]).abs().max())
        max_diff = max(max_diff, difference)
        if difference > 1e-6:
            raise ValueError('Frozen spatial features changed')
        base[i], hidden[i] = pre.numpy(), act.numpy()
        records.append({**row, 'index': i, 'dinoViews': pixels})
        if (i+1) % 128 == 0 or i+1 == len(rows):
            print({'cached': i+1, 'total': len(rows), 'seconds': round(time.monotonic()-started, 2)}, flush=True)
    base.flush(); hidden.flush(); del base, hidden
    torch.save(params, args.out/'parameters.pt')
    if dino.state_hash(model) != state_before:
        raise ValueError('Frozen DINO state changed')
    del model
    enc.verify(sources)
    enc.write(args.out/'index.json', {'kind': CACHE_KIND, 'rows': records,
        'files': {n: enc.sha(args.out/n) for n in ('base.npy', 'activation.npy', 'parameters.pt')},
        'sources': sources, 'runtimeVersions': versions, 'pipeline': dino.pipeline(versions),
        'maxOriginalSpatialDifference': max_diff, 'originalTokensExactlyReproduced': True,
        'frozenDinoStateUnchanged': True, 'threads': torch.get_num_threads(), 'device': 'cpu',
        'seconds': time.monotonic()-started, 'independentFinalTest': False})


def load_cache(path):
    path = Path(path)
    index = enc.read(path/'index.json')
    if index['kind'] != CACHE_KIND:
        raise ValueError('Unexpected cache kind')
    enc.verify(index['sources'])
    enc.verify({str(path/n): h for n, h in index['files'].items()})
    base = np.load(path/'base.npy', mmap_mode='r', allow_pickle=False)
    act = np.load(path/'activation.npy', mmap_mode='r', allow_pickle=False)
    n = len(index['rows'])
    if base.shape != (n, 2, 261, 384) or act.shape != (n, 2, 261, 1536):
        raise ValueError('Invalid cached tensor shape')
    return index, base, act, torch.load(path/'parameters.pt', weights_only=True)


def batches(base, activation, indices, size=16):
    for start in range(0, len(indices), size):
        ids = indices[start:start+size]
        yield ids, torch.from_numpy(np.array(base[ids], copy=True)), torch.from_numpy(np.array(activation[ids], copy=True))


def logits(model, base, activation, indices, size=16):
    model.eval()
    with torch.no_grad():
        return torch.cat([model(b, a) for _, b, a in batches(base, activation, indices, size)])


def fit(base, activation, params, x, y, train_ids, valid_ids, seed, adapt=True,
        epochs=16, patience=5, batch_size=16):
    if (not train_ids or not valid_ids or set(train_ids) & set(valid_ids)
            or len(train_ids) != len(set(train_ids))
            or len(valid_ids) != len(set(valid_ids))):
        raise ValueError('Fitting and selection rows must be nonempty and disjoint')
    # Warm start is fit on this fold only. OOF callers cannot reuse a whole-train head.
    warm, warm_info = train.fit_head(x[train_ids], y[train_ids], x[valid_ids], y[valid_ids],
                                   64, 400, seed, class_weighting='none')
    train.seed_all(seed)
    model = LastProjection(warm, **params)
    model.down.requires_grad_(adapt); model.up.requires_grad_(adapt)
    groups = [{'params': model.head.parameters(), 'lr': .0001}]
    if adapt:
        groups.append({'params': [*model.down.parameters(), *model.up.parameters()], 'lr': .0005})
    opt = torch.optim.AdamW(groups, weight_decay=.03)
    best, best_epoch, state, history = float('inf'), 0, None, []
    rng = np.random.default_rng(seed)
    started = time.monotonic()
    for epoch in range(epochs+1):
        if epoch:
            model.train()
            for ids, b, a in batches(base, activation, rng.permutation(train_ids).tolist(), batch_size):
                opt.zero_grad()
                loss = F.cross_entropy(model(b, a), y[ids])
                loss.backward()
                nn.utils.clip_grad_norm_(model.parameters(), 2.)
                opt.step()
        vl = logits(model, base, activation, valid_ids, batch_size)
        value = float(F.cross_entropy(vl, y[valid_ids]))
        history.append({'epoch': epoch, 'selectionNll': value, 'seconds': time.monotonic()-started})
        if value < best-1e-6:
            best, best_epoch, state = value, epoch, copy.deepcopy(model.state_dict())
        print({'adapt': adapt, **history[-1], 'selectedEpoch': best_epoch}, flush=True)
        if epoch-best_epoch >= patience:
            break
    model.load_state_dict(state)
    return model.eval(), {'warmStart': warm_info, 'adapt': adapt, 'seed': seed,
        'rank': model.rank, 'epochsRun': len(history)-1, 'selectedEpoch': best_epoch,
        'selectionNll': best, 'history': history, 'trainIndices': train_ids,
        'selectionIndices': valid_ids, 'normalization': 'frozen spatial features of fitting rows only',
        'seconds': time.monotonic()-started}


def save_model(path, model, train_ids, selection_ids):
    torch.save({'kind': KIND, 'classes': list(train.CLASSES), 'rank': model.rank,
        'norm_eps': model.norm_eps, 'state': model.state_dict(),
        'trainSampleIds': train_ids, 'selectionSampleIds': selection_ids}, path)


def load_model(path):
    data = torch.load(path, map_location='cpu', weights_only=True)
    if data.get('kind') != KIND or data.get('classes') != list(train.CLASSES):
        raise ValueError('Unsupported LoRA checkpoint')
    state = data['state']
    model = LastProjection(train.Head(spatial.DIMENSIONS, 64), state['norm_weight'],
        state['norm_bias'], data['norm_eps'], state['gamma'], data['rank'])
    model.load_state_dict(state, strict=True)
    return model.eval().requires_grad_(False)


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('--plan', type=Path, required=True)
    p.add_argument('--labels', type=Path, required=True)
    p.add_argument('--inventory', type=Path, required=True)
    p.add_argument('--cache', type=Path, required=True)
    p.add_argument('--out', type=Path, required=True)
    p.add_argument('--limit', type=int)
    a = p.parse_args()
    torch.set_num_threads(1); torch.set_num_interop_threads(1)
    extract(a)
