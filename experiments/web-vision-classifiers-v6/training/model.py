"""Batch-correct prefix/tail training with immutable BN and normalization."""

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
    return encoder.forward_head(encoder.bn2(encoder.conv_head(encoder.blocks[6](prefix))))


def from_prefix(model, prefix):
    return model.head((tail_features(model.encoder, prefix) - model.feature_mean) / model.feature_scale)


def from_features(model, features):
    return model.head((features - model.feature_mean) / model.feature_scale)


def batch_logits(model, images):
    return from_features(model, model.encoder(images))


def configure_tail(model):
    model.eval().requires_grad_(False)
    for name, parameter in model.named_parameters():
        if name.startswith(("encoder.blocks.6.", "encoder.conv_head.", "head.")):
            parameter.requires_grad_(True)
    for module in model.modules():
        if isinstance(module, nn.modules.batchnorm._BatchNorm):
            module.eval().requires_grad_(False)
    names = [name for name, parameter in model.named_parameters() if parameter.requires_grad]
    count = sum(parameter.numel() for parameter in model.parameters() if parameter.requires_grad)
    if count != CONFIG["tail"]["trainableParameterCount"] or len(model.encoder.blocks) != 7 or model.encoder.drop_rate != 0:
        raise ValueError("Unexpected trainable layers or encoder forward contract")
    return names


def immutable_snapshot(model):
    trainable = {name for name, parameter in model.named_parameters() if parameter.requires_grad}
    return {name: value.detach().clone() for name, value in model.state_dict().items() if name not in trainable}


def assert_immutable(model, snapshot):
    state = model.state_dict()
    changed = [name for name, value in snapshot.items() if not torch.equal(value, state[name])]
    if changed:
        raise ValueError(f"Frozen parameter/BN/normalization changed: {changed}")
    if any(module.training for module in model.modules() if isinstance(module, nn.modules.batchnorm._BatchNorm)):
        raise ValueError("BatchNorm entered training mode")


def tensor_sha(value):
    return hashlib.sha256(value.detach().cpu().contiguous().numpy().tobytes()).hexdigest()


def tensor_records(state):
    return {name: {"sha256": tensor_sha(value), "shape": list(value.shape), "dtype": str(value.dtype)}
            for name, value in state.items()}


def state_fingerprint(model):
    digest = hashlib.sha256()
    for name, value in sorted(model.state_dict().items()):
        digest.update(name.encode())
        digest.update(str(value.dtype).encode())
        digest.update(str(list(value.shape)).encode())
        digest.update(value.detach().cpu().contiguous().numpy().tobytes())
    return digest.hexdigest()


def prefix_snapshot(model):
    return {name: value.detach().clone() for name, value in model.state_dict().items()
            if name.startswith(("encoder.conv_stem.", "encoder.bn1."))
            or any(name.startswith(f"encoder.blocks.{index}.") for index in range(6))}


def load_checkpoint(item):
    from contract import verify_record
    verify_record(item)
    with torch.serialization.safe_globals([torch.torch_version.TorchVersion]):
        return torch.load(item["path"], map_location="cpu", weights_only=True)


def compare(left, right, name, atol=1e-4, rtol=1e-4):
    finite = bool(torch.isfinite(left).all() and torch.isfinite(right).all())
    if left.shape != right.shape:
        raise ValueError(f"Shape parity failed: {name}")
    result = {"name": name, "shape": list(left.shape), "maxAbsError": float((left - right).abs().max()),
              "finite": finite, "atol": atol, "rtol": rtol,
              "passed": finite and bool(torch.allclose(left, right, atol=atol, rtol=rtol))}
    if not result["passed"]:
        raise ValueError(f"Path parity failed: {result}")
    return result
