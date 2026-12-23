"""Create reproducible synthetic photos and videos: DEST FIRST_PHOTO PHOTOS FIRST_VIDEO VIDEOS.

The same arguments always give the same bytes. File sizes vary, so that total sizes can be checked too.
"""

import base64
import pathlib
import struct
import sys
import zlib

# Two generated 32x32 H.264 frames without metadata. Android 8 ignores files without a video track.
VIDEO = base64.b64decode(
    "AAAAIGZ0eXBpc29tAAACAGlzb21pc28yYXZjMW1wNDEAAAAIZnJlZQAAACxtZGF0AAAAFmWIhAQ8RigACYbHAAEOaOAAJesnXXgA"
    "AAAGQZo4H+WAAAADBm1vb3YAAABsbXZoZAAAAAAAAAAAAAAAAAAAA+gAAAGQAAEAAAEAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAA"
    "AAAAAQAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAIAAAJVdHJhawAAAFx0a2hkAAAAAwAAAAAA"
    "AAAAAAAAAQAAAAAAAAGQAAAAAAAAAAAAAAAAAAAAAAABAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAQAAAAAAgAAAAIAAA"
    "AAAAJGVkdHMAAAAcZWxzdAAAAAAAAAABAAABkAAAAAAAAQAAAAABzW1kaWEAAAAgbWRoZAAAAAAAAAAAAAAAAAAAKAAAABAAVcQA"
    "AAAAAC1oZGxyAAAAAAAAAAB2aWRlAAAAAAAAAAAAAAAAVmlkZW9IYW5kbGVyAAAAAXhtaW5mAAAAFHZtaGQAAAABAAAAAAAAAAAA"
    "AAAkZGluZgAAABxkcmVmAAAAAAAAAAEAAAAMdXJsIAAAAAEAAAE4c3RibAAAALhzdHNkAAAAAAAAAAEAAACoYXZjMQAAAAAAAAAB"
    "AAAAAAAAAAAAAAAAAAAAAAAgACAASAAAAEgAAAAAAAAAAQxMYXZjIGxpYngyNjQAAAAAAAAAAAAAAAAAAAAAAAAAABj//wAAAC5h"
    "dmNDAULACv/hABZnQsAK2QlsBEAAAAMAQAAAAwKDxImSAQAFaMuDyyAAAAAQcGFzcAAAAAEAAAABAAAAFGJ0cnQAAAAAAAAC0AAA"
    "AAAAAAAYc3R0cwAAAAAAAAABAAAAAgAACAAAAAAUc3RzcwAAAAAAAAABAAAAAQAAABxzdHNjAAAAAAAAAAEAAAABAAAAAgAAAAEA"
    "AAAcc3RzegAAAAAAAAAAAAAAAgAAABoAAAAKAAAAFHN0Y28AAAAAAAAAAQAAADAAAAA9dWR0YQAAADVtZXRhAAAAAAAAACFoZGxy"
    "AAAAAAAAAABtZGlyYXBwbAAAAAAAAAAAAAAAAAhpbHN0"
)


def chunk(name, data):
    return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data))


def photo(index):
    rows = (b"\0" + bytes((index % 256, index // 256 % 256, 200)) * 32) * 32
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">IIBBBBB", 32, 32, 8, 2, 0, 0, 0))
        + chunk(b"tEXt", b"Comment\0" + b"x" * (index % 997))
        + chunk(b"IDAT", zlib.compress(rows))
        + chunk(b"IEND", b"")
    )


def video(index):
    padding = bytes(1000 + index)
    return VIDEO + struct.pack(">I", len(padding) + 8) + b"free" + padding


def main(folder, *numbers):
    first_photo, photos, first_video, videos = map(int, numbers)
    folder = pathlib.Path(folder)
    folder.mkdir(parents=True, exist_ok=True)
    for index in range(first_photo, first_photo + photos):
        (folder / f"synthetic-{index:05}.png").write_bytes(photo(index))
    for index in range(first_video, first_video + videos):
        (folder / f"synthetic-{index:05}.mp4").write_bytes(video(index))


if __name__ == "__main__":
    main(*sys.argv[1:])
