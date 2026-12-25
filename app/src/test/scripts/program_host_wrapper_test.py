# v157 PROGRAM HOST wrapper test (host only, Linux): runs ProgramHost.WRAPPER under bash and busybox sh, ends it by
# closing its stdin, by SIGTERM, and by SIGKILL of the process holding the pipe; checks the program group is gone.
# usage: python3 -I app/src/test/scripts/program_host_wrapper_test.py <empty scratch dir>   (PROG= / MODES= optional)
import re, subprocess, sys, os, time, signal
src=open(os.path.join(os.path.dirname(os.path.abspath(__file__)),'../../main/java/com/termux/shadereditor/service/ProgramHost.java')).read()
blk=src[src.index('static final String WRAPPER ='):]
blk=blk[:blk.index(';\n')+1]
lits=re.findall(r'"((?:[^"\\]|\\.)*)"', blk)
W=''.join(l.replace('\\"','"').replace('\\\\','\\') for l in lits)
here=sys.argv[1] if len(sys.argv)>1 else '/tmp'
def alive(pid):
    try:
        with open(f'/proc/{pid}/stat') as f: st=f.read().split(')')[-1].split()[0]
        return st!='Z'
    except FileNotFoundError: return False
def group(pg):
    out=[]
    for d in os.listdir('/proc'):
        if d.isdigit():
            try:
                f=open(f'/proc/{d}/stat').read().split(')')[-1].split()
                if int(f[2])==pg and f[0]!='Z': out.append(int(d))
            except Exception: pass
    return out
prog=os.environ.get("PROG","sleep 300 & sleep 301; echo never")
def run(sysh, mode):
    pidf=f'{here}/t.pid'
    if os.path.exists(pidf): os.unlink(pidf)
    if mode=='parentkill':
        # an intermediate parent holds the pipe, then gets SIGKILL
        par=subprocess.Popen([sys.executable,'-c',
          'import subprocess,sys,time;p=subprocess.Popen(sys.argv[1:],stdin=subprocess.PIPE);time.sleep(600)',
          sysh,'-c',W,'shadereditor-program',pidf,'/usr/bin/setsid','/bin/sh',prog])
    else:
        par=subprocess.Popen([sysh,'-c',W,'shadereditor-program',pidf,'/usr/bin/setsid','/bin/sh',prog],stdin=subprocess.PIPE)
    for _ in range(50):
        if os.path.exists(pidf) and open(pidf).read().strip(): break
        time.sleep(0.05)
    time.sleep(0.3)
    wp,cp=map(int,open(pidf).read().split())
    g=group(cp)
    before=len(g)
    t0=time.time()
    if mode=='close': par.stdin.close()
    elif mode=='term': os.kill(wp,signal.SIGTERM)
    elif mode=='parentkill': os.kill(par.pid,signal.SIGKILL)
    for _ in range(60):
        if not group(cp) and not alive(wp): break
        time.sleep(0.1)
    left=group(cp)
    print(f'{os.path.basename(sysh):8s} {mode:10s} group before={before} (pgid {cp}) left={left} wrapper alive={alive(wp)} pidfile={os.path.exists(pidf)} {time.time()-t0:.2f}s', 'OK' if before>=2 and not left and not alive(wp) else 'FAIL')
    try: par.wait(2)
    except Exception: pass
for sh in ['/bin/bash','BB']:
    sysh=sh
    if sh=='BB':
        os.makedirs(f'{here}/bb',exist_ok=True)
        if not os.path.exists(f'{here}/bb/sh'): os.symlink('/usr/bin/busybox',f'{here}/bb/sh')
        sysh=f'{here}/bb/sh'
    for m in os.environ.get('MODES','close term parentkill').split():
        run(sysh,m)
