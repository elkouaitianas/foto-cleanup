"""Create synthetic photos with an invented location: DEST.

a1 and a2 are identical. b1 has the same length and image, and differs only in the location.
"""

import base64
import pathlib
import struct
import sys

# A generated 32x32 image of one color, without metadata.
IMAGE = base64.b64decode(
    "/9j/2wBDABsSFBcUERsXFhceHBsgKEIrKCUlKFE6PTBCYFVlZF9VXVtqeJmBanGQc1tdhbWGkJ6jq62rZ4C8ybqmx5moq6T/2wBDARweHigjKE"
    "4rK06kbl1upKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKSkpKT/wAARCAAgACADASIAAhEBAxEB/8QAFQAB"
    "AQAAAAAAAAAAAAAAAAAAAAP/xAAUEAEAAAAAAAAAAAAAAAAAAAAA/8QAFQEBAQAAAAAAAAAAAAAAAAAAAAT/xAAUEQEAAAAAAAAAAAAAAAAAAA"
    "AA/9oADAMBAAIRAxEAPwCAC9EAAAAAA//Z"
)


def location(latitude, longitude):
    """EXIF with only the position, in whole degrees."""
    offset = 8 + 2 + 12 + 4
    values = offset + 2 + 4 * 12 + 4
    degrees = lambda value: struct.pack("<6I", value, 1, 0, 1, 0, 1)
    text = lambda tag, value: struct.pack("<HHI4s", tag, 2, 2, value)
    rational = lambda tag, at: struct.pack("<HHII", tag, 5, 3, at)
    tiff = b"II*\0" + struct.pack("<I", 8)
    tiff += struct.pack("<H", 1) + struct.pack("<HHII", 0x8825, 4, 1, offset) + bytes(4)
    tiff += struct.pack("<H", 4) + text(1, b"N\0") + rational(2, values)
    tiff += text(3, b"E\0") + rational(4, values + 24) + bytes(4)
    tiff += degrees(latitude) + degrees(longitude)
    data = b"Exif\0\0" + tiff
    return b"\xff\xe1" + struct.pack(">H", len(data) + 2) + data


def photo(latitude, longitude):
    return IMAGE[:2] + location(latitude, longitude) + IMAGE[2:]


def main(folder):
    folder = pathlib.Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    for name, position in {"a1": (10, 20), "a2": (10, 20), "b1": (30, 40)}.items():
        (folder / f"{name}.jpg").write_bytes(photo(*position))


if __name__ == "__main__":
    main(*sys.argv[1:])
