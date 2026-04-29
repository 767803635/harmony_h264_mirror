from __future__ import annotations

from dataclasses import dataclass
from functools import lru_cache
from pathlib import Path
from typing import Iterable
import zipfile

import grpc
from google.protobuf import descriptor_pb2, descriptor_pool, message_factory


SCRCPY_SOCKET = "localabstract:scrcpy_grpc_socket"
UITEST_SOCKET = "localabstract:uitest_socket"
DEFAULT_HYPIUM_EXTENSION = "libscreen_casting.z.so"
DEFAULT_HYPIUM_REMOTE_EXTENSION = "/data/local/tmp/libscreen_casting.z.so"
DEFAULT_HYPIUM_JAR_RESOURCE = "libscrcpy/libscrcpy_server_unix_6.5-20260313.z.so"


@dataclass(frozen=True)
class ScrcpyMessages:
    Empty: type
    ParamValue: type
    ReplyMessage: type
    ReplyEndMessage: type


def _message_class(pool: descriptor_pool.DescriptorPool, name: str):
    descriptor = pool.FindMessageTypeByName(name)
    return message_factory.GetMessageClass(descriptor)


@lru_cache(maxsize=1)
def get_scrcpy_messages() -> ScrcpyMessages:
    file_proto = descriptor_pb2.FileDescriptorProto()
    file_proto.name = "scrcpy.proto"
    file_proto.syntax = "proto3"

    empty = file_proto.message_type.add()
    empty.name = "Empty"

    param_value = file_proto.message_type.add()
    param_value.name = "ParamValue"
    values_oneof = param_value.oneof_decl.add()
    values_oneof.name = "values"
    _add_field(param_value, "val_int", 1, descriptor_pb2.FieldDescriptorProto.TYPE_INT64, oneof_index=0)
    _add_field(param_value, "val_double", 2, descriptor_pb2.FieldDescriptorProto.TYPE_DOUBLE, oneof_index=0)
    _add_field(param_value, "val_string", 3, descriptor_pb2.FieldDescriptorProto.TYPE_STRING, oneof_index=0)
    _add_field(param_value, "val_bool", 4, descriptor_pb2.FieldDescriptorProto.TYPE_BOOL, oneof_index=0)
    _add_field(param_value, "val_bytes", 5, descriptor_pb2.FieldDescriptorProto.TYPE_BYTES, oneof_index=0)
    _add_field(param_value, "val_float", 6, descriptor_pb2.FieldDescriptorProto.TYPE_FLOAT, oneof_index=0)

    reply = file_proto.message_type.add()
    reply.name = "ReplyMessage"
    _add_field(reply, "data", 1, descriptor_pb2.FieldDescriptorProto.TYPE_STRING)
    _add_field(reply, "reply_type", 2, descriptor_pb2.FieldDescriptorProto.TYPE_INT32)

    payload_entry = reply.nested_type.add()
    payload_entry.name = "PayloadEntry"
    payload_entry.options.map_entry = True
    _add_field(payload_entry, "key", 1, descriptor_pb2.FieldDescriptorProto.TYPE_STRING)
    _add_field(
        payload_entry,
        "value",
        2,
        descriptor_pb2.FieldDescriptorProto.TYPE_MESSAGE,
        type_name=".ParamValue",
    )
    _add_field(
        reply,
        "payload",
        3,
        descriptor_pb2.FieldDescriptorProto.TYPE_MESSAGE,
        label=descriptor_pb2.FieldDescriptorProto.LABEL_REPEATED,
        type_name=".ReplyMessage.PayloadEntry",
    )

    reply_end = file_proto.message_type.add()
    reply_end.name = "ReplyEndMessage"
    _add_field(reply_end, "result", 1, descriptor_pb2.FieldDescriptorProto.TYPE_INT32)

    pool = descriptor_pool.DescriptorPool()
    pool.Add(file_proto)
    return ScrcpyMessages(
        Empty=_message_class(pool, "Empty"),
        ParamValue=_message_class(pool, "ParamValue"),
        ReplyMessage=_message_class(pool, "ReplyMessage"),
        ReplyEndMessage=_message_class(pool, "ReplyEndMessage"),
    )


def _add_field(
    message,
    name: str,
    number: int,
    field_type: int,
    *,
    label: int = descriptor_pb2.FieldDescriptorProto.LABEL_OPTIONAL,
    type_name: str | None = None,
    oneof_index: int | None = None,
) -> None:
    field = message.field.add()
    field.name = name
    field.number = number
    field.label = label
    field.type = field_type
    if type_name:
        field.type_name = type_name
    if oneof_index is not None:
        field.oneof_index = oneof_index


def extract_h264_payload(reply_message) -> bytes:
    payload = getattr(reply_message, "payload", {})
    data_value = payload.get("data") if hasattr(payload, "get") else None
    if data_value is not None and data_value.WhichOneof("values") == "val_bytes":
        return bytes(data_value.val_bytes)

    data = getattr(reply_message, "data", "")
    if data:
        return data.encode("latin1")
    return b""


def iter_scrcpy_h264(host: str, port: int, timeout_seconds: float | None = None) -> Iterable[bytes]:
    messages = get_scrcpy_messages()
    options = [("grpc.max_receive_message_length", 64 * 1024 * 1024)]
    target = f"{host}:{port}"
    channel = grpc.insecure_channel(target, options=options)
    try:
        stub = channel.unary_stream(
            "/ScrcpyService/onStart",
            request_serializer=messages.Empty.SerializeToString,
            response_deserializer=messages.ReplyMessage.FromString,
        )
        request = messages.Empty()
        stream = stub(request, timeout=timeout_seconds)
        for reply in stream:
            chunk = extract_h264_payload(reply)
            if chunk:
                yield chunk
    finally:
        channel.close()


def build_hypium_start_command(
    *,
    extension_name: str = DEFAULT_HYPIUM_EXTENSION,
    scale: int = 1,
    frame_rate: int = 120,
    bit_rate: int = 31_457_280,
    port: int = 5000,
    iframe_interval: int = 2000,
) -> str:
    return (
        f"uitest start-daemon singleness --extension-name {extension_name} "
        f"-scale {scale} -frameRate {frame_rate} -bitRate {bit_rate} "
        f"-p {port} -iFrameInterval {iframe_interval} >/dev/null 2>&1 &"
    )


def extract_hypium_extension_from_jar(
    jar_path: str | Path,
    resource_name: str,
    output_dir: str | Path,
    *,
    extension_name: str = DEFAULT_HYPIUM_EXTENSION,
) -> Path:
    jar_path = Path(jar_path)
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    output_path = output_dir / extension_name

    with zipfile.ZipFile(jar_path) as archive:
        try:
            data = archive.read(resource_name)
        except KeyError as exc:
            raise FileNotFoundError(
                f"Cannot find {resource_name} in {jar_path}"
            ) from exc

    output_path.write_bytes(data)
    return output_path


def build_ui_click_command(hdc: str, x: int, y: int) -> list[str]:
    return [hdc, "shell", "uitest", "uiInput", "click", str(int(x)), str(int(y))]


def build_ui_swipe_command(
    hdc: str,
    from_x: int,
    from_y: int,
    to_x: int,
    to_y: int,
    *,
    velocity: int = 600,
) -> list[str]:
    return [
        hdc,
        "shell",
        "uitest",
        "uiInput",
        "swipe",
        str(int(from_x)),
        str(int(from_y)),
        str(int(to_x)),
        str(int(to_y)),
        str(int(velocity)),
    ]
