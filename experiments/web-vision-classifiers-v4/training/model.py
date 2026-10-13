"""Batched CPU prefix/tail paths; unchanged batch-one graph is used for export."""

import hashlib
import torch
from torch import nn

from contract import CONFIG


def prefix_features(encoder, images):
    value = encoder.bn1(encoder.conv_stem(images))
    for stage in list(encoder.blocks)[:-1]:
        value = stage(value)
    return value


def tail_features(encoder, prefix):
    value = encoder.blocks[6](prefix)
    value = encoder.bn2(encoder.conv_head(value))
    return encoder.forward_head(value)


def from_prefix(model, prefix):
    features = tail_features(model.encoder, prefix)
    return model.head((features - model.feature_mean) / model.feature_scale)


def batch_logits(model, images):
    features = model.encoder(images)
    return model.head((features - model.feature_mean) / model.feature_scale)


def configure_tail(model):
    model.eval()
    for parameter in model.parameters():
        parameter.requires_grad_(False)
    for name, parameter in model.named_parameters():
        if name.startswith(("encoder.blocks.6.", "encoder.conv_head.", "head.")):
            parameter.requires_grad_(True)
    for module in model.modules():
        if isinstance(module, nn.modules.batchnorm._BatchNorm):
            module.eval()
            for parameter in module.parameters():
                parameter.requires_grad_(False)
    names = [name for name, value in model.named_parameters() if value.requires_grad]
    count = sum(value.numel() for value in model.parameters() if value.requires_grad)
    if count != CONFIG["tail"]["trainableParameterCount"]:
        raise ValueError(f"Unexpected trainable parameter count: {count}")
    if model.encoder.drop_rate != 0 or len(model.encoder.blocks) != 7:
        raise ValueError("Unexpected encoder forward contract")
    return names


def immutable_snapshot(model):
    trainable = {name for name, value in model.named_parameters() if value.requires_grad}
    return {name: value.detach().clone() for name, value in model.state_dict().items() if name not in trainable}


def assert_immutable(model, snapshot):
    state = model.state_dict()
    changed = [name for name, value in snapshot.items() if not torch.equal(state[name], value)]
    if changed:
        raise ValueError(f"Frozen parameter/BN/normalization changed: {changed}")
    if any(module.training for module in model.modules() if isinstance(module, nn.modules.batchnorm._BatchNorm)):
        raise ValueError("BatchNorm entered training mode")


def tensor_records(state):
    return {name: {"shape": list(value.shape), "dtype": str(value.dtype),
                   "sha256": hashlib.sha256(value.detach().cpu().contiguous().numpy().tobytes()).hexdigest()}
            for name, value in state.items()}


def compare(left, right, atol, rtol, name):
    finite = bool(torch.isfinite(left).all() and torch.isfinite(right).all())
    passed = finite and left.shape == right.shape and bool(torch.allclose(left, right, atol=atol, rtol=rtol))
    result = {"name": name, "shape": list(left.shape), "atol": atol, "rtol": rtol,
              "maxAbsError": float((left - right).abs().max()), "finite": finite, "passed": passed}
    if not passed:
        raise ValueError(f"Path parity failed: {result}")
    return result
