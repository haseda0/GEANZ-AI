---
name: geanz-desktop-ops
description: Diagnosa sistem Windows, kontrol aplikasi/UI, manajemen file lokal, serta verifikasi status laptop sebelum dan sesudah aksi desktop di GEANZ Assistant.
---

# GEANZ Desktop & System Operations

1. Untuk informasi sistem paralel (`status`, `battery_status`, `wifi_status`, `disk_usage`, `uptime`, `top_processes`), jalankan pembacaan read-only lebih dulu sebelum tindakan perbaikan.
2. Sebelum menutup, memindahkan, atau memodifikasi file/aplikasi, verifikasi target lewat `list_windows`, `list_apps`, atau `search_all_drives`.
3. Setelah aksi mutasi UI/file, selalu cek ulang hasil nyata dan jangan melaporkan selesai jika keluaran langkah sebelumnya gagal.
