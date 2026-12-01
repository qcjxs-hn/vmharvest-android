"""Generate synthetic three-label ONNX fixtures. Usage: python probe/classifier_fixtures.py <empty-temp-dir>."""
import struct
import sys
from pathlib import Path


def varint(value):
    out = bytearray()
    while value >= 128:
        out.append((value & 127) | 128)
        value >>= 7
    out.append(value)
    return bytes(out)


def field(tag, value):
    if isinstance(value, int):
        return varint(tag << 3) + varint(value)
    if isinstance(value, str):
        value = value.encode()
    return varint(tag << 3 | 2) + varint(len(value)) + value


def value_info(name, shape):
    dims = b"".join(field(1, field(1, d)) for d in shape)
    return field(1, name) + field(2, field(1, field(1, 1) + field(2, dims)))


def model(scores, *, width=224, domain="", external=False):
    # ModelProto > GraphProto > Constant node with one float TensorProto attribute.
    tensor = field(1, 1) + field(1, len(scores)) + field(2, 1)
    if external:
        tensor += field(13, field(1, "location") + field(2, "absent.bin")) + field(14, 1)
    else:
        tensor += field(9, struct.pack("<" + "f" * len(scores), *scores))
    attribute = field(1, "value") + field(20, 4) + field(5, tensor)
    node = field(2, "scores") + field(4, "Constant") + field(5, attribute)
    if domain:
        node += field(7, domain)
    graph = field(1, node) + field(2, "test") + field(11, value_info("image", [1, 3, 224, width]))
    graph += field(12, value_info("scores", [1, len(scores)]))
    return field(1, 9) + field(7, graph) + field(8, field(2, 13))


def write_fixtures(directory):
    directory.mkdir(parents=True, exist_ok=True)
    cases = {
        "inventory": model([1, 0, 0]), "role_info": model([0, 1, 0]), "other": model([0, 0, 1]),
        "invalid_shape": model([1, 0, 0], width=223), "extra_output_values": model([1, 0, 0, 0]),
        "invalid_scores": model([1, 1, 1]), "nonfinite": model([float("nan"), 0, 1]),
        "external": model([1, 0, 0], external=True), "custom": model([1, 0, 0], domain="local.test"),
    }
    for name, contents in cases.items():
        with (directory / (name + ".onnx")).open("xb") as handle:
            handle.write(contents)


if __name__ == "__main__":
    write_fixtures(Path(sys.argv[1]))
