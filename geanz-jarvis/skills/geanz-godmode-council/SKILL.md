---
name: geanz-godmode-council
description: Orkestrasi multi-tahap Godmode (Planner, Parallel Read Workers, Verifier, dan Cross-Model Critic) untuk tugas riset kompleks, debug arsitektur, dan analisis keputusan strategis.
---

# GEANZ Godmode Orchestration & Council

1. Pecah tugas besar menjadi dua jalur: pengumpulan bukti read-only paralel dan eksekusi aksi berurutan yang aman.
2. Prioritaskan model tier `frontier` untuk tugas debug berat, perancangan arsitektur, dan analisis strategis; gunakan tier `eco` untuk respons kasual.
3. Jalankan Verification Gate: setiap klaim selesai wajib ditopang keluaran nyata dari langkah yang dijalankan tanpa menutupi kegagalan.
