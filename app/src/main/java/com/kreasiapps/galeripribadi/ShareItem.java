package com.kreasiapps.galeripribadi;

import java.io.File;

/** Satu gambar yang diterima lewat share intent, ditahan di cache
 *  sampai pengguna membuka kunci galeri. */
final class ShareItem {
    final File file;
    final String name;
    final String type;
    final long size;

    ShareItem(File file, String name, String type, long size) {
        this.file = file;
        this.name = name;
        this.type = type;
        this.size = size;
    }
}
