"""Package the project's unmodified launcher PNGs as Windows icon resources."""
from pathlib import Path
import struct
import sys

folder = Path(sys.argv[1])
images = [Path(source).read_bytes() for source in sys.argv[2:]]
offset = 6 + len(images)*16
with (folder / 'prelude.ico').open('wb') as out:
    out.write(struct.pack('<HHH', 0, 1, len(images)))
    for png in images:
        x, y = struct.unpack_from('>II', png, 16)
        if not (png.startswith(b'\x89PNG\r\n\x1a\n') and 0 < x == y <= 255):
            raise ValueError('Expected square launcher PNG')
        out.write(struct.pack('<BBBBHHII', x, y, 0, 0, 1, 32, len(png), offset))
        offset += len(png)
    out.writelines(images)
(folder / 'prelude.rc').write_text('1 ICON "prelude.ico"\n', encoding='ascii')
