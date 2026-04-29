# Next Step: Product-grade HoKit/scrcpy-like Architecture

最小 Demo 成功后，下一步建议改成下面结构：

```text
Windows App
  |
  | hdc file send mirror_service -> /data/local/tmp/
  | hdc shell chmod +x /data/local/tmp/mirror_service
  | hdc fport tcp:27183 localabstract:mirror
  |
  v
Harmony Device Service
  1. Screen capture
  2. H.264 hardware encode
  3. Socket write Annex-B stream
  4. Receive input events from PC
```

PC 端：

```text
TCP socket
  -> H.264 parser
  -> FFmpeg / DXVA2 / D3D11VA decode
  -> DirectX / SDL / Qt render
```

关键优化：

- H.264 Annex-B 格式：00 00 00 01 NALU
- 禁 B 帧
- GOP 低一些，例如 30
- zerolatency
- PC 端 nobuffer
- USB 优先
