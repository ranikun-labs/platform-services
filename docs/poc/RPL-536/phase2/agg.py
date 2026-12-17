import json,statistics as st,sys
R=[json.loads(l) for l in open(sys.argv[1])]
def pct(a,p):
    a=sorted(a); k=(len(a)-1)*p; f=int(k); return a[f] if f==len(a)-1 else a[f]+(a[f+1]-a[f])*(k-f)
def s(a): return f"n={len(a)} p50={pct(a,.5):.1f} p95={pct(a,.95):.1f} max={max(a):.1f}" if a else "n=0"
print("errors:",sum(1 for r in R if r.get("fn_error") or r.get("status")!=200),"/",len(R))
for m in (1024,2048):
  for sn in (False,True):
    g=[r for r in R if r["memory"]==m and r["snapstart"]==sn]
    c=[r for r in g if r["sample"] in("cold","restore")]
    w=[r for r in g if r["sample"]=="warm"]
    f=[r for r in g if r["sample"]=="first_after_start"]
    print(f"== {m}MB SnapStart={'ON' if sn else 'OFF'} opt={sorted({r.get('optimization') for r in c})} versions={sorted({r['version'] for r in g},key=int)}")
    print(" init_ms   ",s([r["init_ms"] for r in c if r["init_ms"]]))
    print(" restore_ms",s([r["restore_ms"] for r in c if r["restore_ms"]]))
    print(" cold/restore client_ms",s([r["client_ms"] for r in c]))
    print(" cold/restore billed_ms",s([r["billed_ms"]+(r["billed_restore_ms"] or 0) for r in c]))
    print(" 2nd req client_ms",s([r["client_ms"] for r in f]))
    print(" warm duration_ms",s([r["duration_ms"] for r in w]))
    print(" warm client_ms  ",s([r["client_ms"] for r in w]))
    print(" warm billed_ms  ",s([r["billed_ms"] for r in w]))
    print(" max_mem_mb",max(r["max_mem_mb"] for r in g))
