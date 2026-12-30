"""Ổ đĩa của máy ghi được bao lâu thì sụp? Ghi đè vòng quanh một file 512 MB như WAL (16 KB rồi fdatasync, không nghỉ), không có Postgres hay app.
Mỗi giây in: epoch, số lần ghi, fsync p50 và max (ms), đã ghi bao nhiêu GB. Dùng: python3 scripts/bench_disk.py [giây, mặc định 400]. Ghi vài GB; xong thì phải để ổ nghỉ rồi mới đo việc khác."""
import os,time,sys
fd=os.open("/var/tmp/.disk-writer",os.O_RDWR|os.O_CREAT,0o600); os.unlink("/var/tmp/.disk-writer")
z=os.urandom(1<<20)
for i in range(512): os.pwrite(fd,z,i<<20)
os.fsync(fd); time.sleep(5); b=os.urandom(16384); pos=0; end=time.time()+float((sys.argv[1:] or [400])[0]); total=0
while time.time()<end:
    t=time.monotonic(); w=[]
    while time.monotonic()-t<1:
        os.pwrite(fd,b,pos); a=time.monotonic(); os.fdatasync(fd); w.append((time.monotonic()-a)*1e3); pos=(pos+16384)%(512<<20)
    total+=len(w)*16384; w.sort(); print(int(time.time()),len(w),f"{w[len(w)//2]:.2f} {w[-1]:.1f} {total/1e9:.2f}GB",flush=True)
