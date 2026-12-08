#!/usr/bin/env python3
"""Decodes QR images emitted by the C# encoder using two independent decoders (ZBar, OpenCV-Aruco) and compares payloads.
Usage: dotnet run --project windows/AirLink.Core.Tests -- --emit-qr /tmp/qr && python3 tools/verify_qr.py /tmp/qr"""
import sys, glob, os, subprocess, cv2
d = sys.argv[1]; ok = bad = 0
for f in sorted(glob.glob(os.path.join(d, "qr*.pgm"))):
    want = open(f[:-4] + ".txt").read()
    z = subprocess.run(["zbarimg", "--raw", "-q", f], capture_output=True, text=True).stdout.strip() == want
    c = cv2.QRCodeDetectorAruco().detectAndDecode(cv2.imread(f, 0))[0] == want
    if z and c: ok += 1; print(f"PASS  {os.path.basename(f)} ({len(want)} chars)  zbar+opencv")
    else: bad += 1; print(f"FAIL  {os.path.basename(f)}: zbar={z} opencv={c}")
print(f"{ok} decoded by both, {bad} failed"); sys.exit(1 if bad else 0)
