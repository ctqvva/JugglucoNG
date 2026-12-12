"""Minimal Unicorn harness for executing an arm64 Android .so's functions.

Loads LOAD segments at VA 0, applies RELATIVE/defined-symbol relocations,
points undefined-symbol GOT/data slots at PLT stubs, and intercepts calls
to imported libc/liblog functions with Python implementations (including
AArch64 va_list handling for the printf family). Internal functions —
including the vendor's own AES/OFB code — execute for real.

Requires: unicorn, lief, and objdump (from LLVM/binutils) on PATH, used
once per library to map PLT stub addresses to symbol names.
"""
import hashlib
import os
import re
import struct
import subprocess
import tempfile

from unicorn import *
from unicorn.arm64_const import *
import lief
STOP=0x3f000000
STACK=0x30000000; STACK_SZ=0x100000
HEAP=0x32000000; HEAP_SZ=0x4000000
TLS=0x38000000
MAP_SZ=0x200000

def _objdump_asm(so_path):
    """Run objdump once per library and cache the text by content hash."""
    digest = hashlib.sha256(open(so_path, "rb").read()).hexdigest()[:16]
    cache = os.path.join(tempfile.gettempdir(), f"sibionics-oracle-{digest}.asm")
    if not os.path.exists(cache):
        out = subprocess.run(["objdump", "-d", so_path],
                             capture_output=True, text=True, check=True).stdout
        with open(cache, "w") as fh:
            fh.write(out)
    return open(cache).read()


class Emu:
    def __init__(self, so_path):
        self.so_path = so_path
        self.bin = lief.parse(so_path)
        self.uc=Uc(UC_ARCH_ARM64, UC_MODE_LITTLE_ENDIAN)
        self.uc.mem_map(0, MAP_SZ, UC_PROT_ALL)
        data=open(so_path,"rb").read(); self.data=data
        for seg in self.bin.segments:
            if seg.type==lief.ELF.Segment.TYPE.LOAD:
                content=bytes(seg.content)
                self.uc.mem_write(seg.virtual_address, content)
        # plt stub map (addr->name) from objdump annotations, needed for relocs
        _asm=_objdump_asm(so_path)
        self.plt={}
        for m in re.finditer(r"bl\s+0x([0-9a-f]+) <([^>]+)@plt>", _asm):
            self.plt.setdefault(int(m.group(1),16), m.group(2))
        self.plt_by_name={v:k for k,v in self.plt.items()}
        # relocations
        for rel in self.bin.relocations:
            addr=rel.address
            t=str(rel.type)
            if "RELATIVE" in t:
                val=rel.addend & (2**64-1)
                self.uc.mem_write(addr, struct.pack("<Q", val))
            elif rel.symbol and rel.symbol.value:
                self.uc.mem_write(addr, struct.pack("<Q", rel.symbol.value & (2**64-1)))
            elif rel.symbol and rel.symbol.name in self.plt_by_name:
                self.uc.mem_write(addr, struct.pack("<Q", self.plt_by_name[rel.symbol.name]))
        self.uc.mem_map(STACK, STACK_SZ, UC_PROT_ALL)
        self.uc.mem_map(STOP, 0x1000, UC_PROT_ALL)
        self.uc.mem_map(HEAP, HEAP_SZ, UC_PROT_ALL)
        self.uc.mem_map(TLS, 0x1000, UC_PROT_ALL)
        self.uc.mem_write(TLS+0x28, struct.pack("<Q", 0x1122334455667788))
        self.uc.reg_write(UC_ARM64_REG_TPIDR_EL0, TLS)
        self.heap_ptr=HEAP
        self.trace=True; self._trace=[]
        # plt import hook map from objdump annotations
        self.plt={}
        asm=_asm
        for m in re.finditer(r"bl\s+0x([0-9a-f]+) <([^>]+)@plt>", asm):
            self.plt.setdefault(int(m.group(1),16), m.group(2))
        self.uc.hook_add(UC_HOOK_CODE, self._hook_code)
        self.syms={}
        self.undefined=set()
        try:
            for sy in self.bin.imported_symbols: self.undefined.add(sy.name)
        except Exception: pass
        self._imp_seen=set()
        # run .init_array ctors (after relocs) like the Android linker would
        for sec in self.bin.sections:
            if sec.name==".init_array":
                raw=bytes(self.uc.mem_read(sec.virtual_address, sec.size))
                for off in range(0,len(raw),8):
                    fn=struct.unpack("<Q",raw[off:off+8])[0]
                    if fn and fn!=STOP:
                        try:
                            r=self.call(fn,[0,0,0],max_insns=5_000_000)
                            print(f"[ctor] {fn:#x} -> {r:#x}")
                        except Exception as e:
                            print(f"[ctor] {fn:#x} failed: {e}")
        for s in self.bin.exported_symbols:
            self.syms[s.name]=s.value
    # ---- helpers
    def alloc(self, n, align=16):
        p=(self.heap_ptr+align-1)//align*align
        self.heap_ptr=p+n+align
        return p
    def put(self, addr, data): self.uc.mem_write(addr, data)
    def get(self, addr, n): return bytes(self.uc.mem_read(addr,n))
    def alloc_bytes(self, data):
        p=self.alloc(max(len(data),1)); self.put(p,data); return p
    def cstr(self, addr, maxlen=100000):
        out=b""
        for i in range(0,maxlen,4096):
            chunk=bytes(self.uc.mem_read(addr+i,4096))
            z=chunk.find(b"\0")
            if z>=0: return out+chunk[:z]
            out+=chunk
        return out
    def arg(self,i): return self.uc.reg_read(UC_ARM64_REG_X0+i)
    def setret(self,v):
        self.uc.reg_write(UC_ARM64_REG_X0, v & (2**64-1))
        self.uc.reg_write(UC_ARM64_REG_PC, self.uc.reg_read(UC_ARM64_REG_X30))
    def call(self, addr, args, max_insns=30_000_000):
        regs=[UC_ARM64_REG_X0,UC_ARM64_REG_X1,UC_ARM64_REG_X2,UC_ARM64_REG_X3,UC_ARM64_REG_X4,UC_ARM64_REG_X5,UC_ARM64_REG_X6,UC_ARM64_REG_X7]
        for r,v in zip(regs,args): self.uc.reg_write(r, v & (2**64-1))
        self.uc.reg_write(UC_ARM64_REG_SP, STACK+STACK_SZ-0x1000)
        self.uc.reg_write(UC_ARM64_REG_X30, STOP)
        try:
            self.uc.emu_start(addr, STOP, count=max_insns)
        except UcError as e:
            pc=self.uc.reg_read(UC_ARM64_REG_PC)
            raise RuntimeError(f"emu error {e} at pc={pc:#x} func={addr:#x}") from e
        return self.uc.reg_read(UC_ARM64_REG_X0)
    # ---- plt hooks
    def _hook_code(self, uc, address, size, user):
        if getattr(self,'trace',False):
            self._trace.append(address); 
            if len(self._trace)>120: self._trace.pop(0)
        if address==STOP:
            uc.emu_stop(); return
        name=self.plt.get(address)
        if name is None: return
        fn=getattr(self,"imp_"+name,None)
        if fn is None:
            if name in self.undefined:
                if name not in self._imp_seen:
                    self._imp_seen.add(name)
                    print(f"[imp-missing] {name} args={[hex(self.arg(i)) for i in range(4)]} -> 0")
                self.setret(0); return
            return
        fn()
    # imports
    def imp___memcpy_chk(self):
        dst,src,n=self.arg(0),self.arg(1),self.arg(2)
        self.put(dst,self.get(src,n)); self.setret(dst)
    def imp_memcpy(self):
        dst,src,n=self.arg(0),self.arg(1),self.arg(2)
        self.put(dst,self.get(src,n)); self.setret(dst)
    def imp_memmove(self):
        dst,src,n=self.arg(0),self.arg(1),self.arg(2)
        self.put(dst,self.get(src,n)); self.setret(dst)
    def imp_memset(self):
        dst,c,n=self.arg(0),self.arg(1)&0xff,self.arg(2)
        self.put(dst,bytes([c])*n); self.setret(dst)
    def imp_strlen(self):
        self.setret(len(self.cstr(self.arg(0))))
    imp___strlen_chk=imp_strlen
    def imp_memcmp(self):
        n=self.arg(2)
        if n>4096: self.setret(-1); return
        a=self.get(self.arg(0),n); b=self.get(self.arg(1),n)
        r=0
        if a!=b:
            for x,y in zip(a,b):
                if x!=y: r=x-y; break
        self.setret(r & (2**64-1) if r<0 else r)
    def imp___strcpy_chk(self):
        dst,src=self.arg(0),self.arg(1); s=self.cstr(src); self.put(dst,s+b"\0"); self.setret(dst)
    imp_strcpy=imp___strcpy_chk
    def imp___strncpy_chk2(self):
        dst,src,n=self.arg(0),self.arg(1),self.arg(2); s=self.cstr(src)[:n]; self.put(dst,s+b"\0"*(n-len(s))); self.setret(dst)
    def imp___strchr_chk(self):
        p=self.arg(0); c=self.arg(1)&0xff; s=self.cstr(p); i=s.find(bytes([c])); self.setret(p+i if i>=0 else 0)
    def imp___strrchr_chk(self):
        p=self.arg(0); c=self.arg(1)&0xff; s=self.cstr(p); i=s.rfind(bytes([c])); self.setret(p+i if i>=0 else 0)
    def imp_memchr(self):
        p,c,n=self.arg(0),self.arg(1)&0xff,self.arg(2); b=self.get(p,n); i=b.find(bytes([c])); self.setret(p+i if i>=0 else 0)
    def imp_malloc(self):
        n=self.arg(0); p=self.alloc(max(n,16)); self.setret(p)
    def imp_calloc(self):
        nmemb,sz=self.arg(0),self.arg(1); p=self.alloc(max(nmemb*sz,16)); self.put(p,bytes(nmemb*sz)); self.setret(p)
    def imp_realloc(self):
        p=self.alloc(max(self.arg(1),16)); self.put(p,self.get(self.arg(0),min(self.arg(1),4096))); self.setret(p)
    def imp_free(self): self.setret(0)
    def imp___android_log_print(self): self.setret(0)
    def _va_reader(self, ap):
        import struct as _st
        raw=self.get(ap,32)
        stack,gr_top,vr_top=_st.unpack("<QQQ",raw[:24])
        gr_offs,fp_offs=_st.unpack("<ii",raw[24:32])
        st={"gr":gr_offs,"fp":fp_offs}
        def gp():
            off=st["gr"]
            if off>=40: addr=stack+(off-40)
            else: addr=gr_top+off
            st["gr"]=off+8
            return _st.unpack("<Q",self.get(addr,8))[0]
        def fp():
            off=st["fp"]
            addr=vr_top+off
            st["fp"]=off+16
            return _st.unpack("<Q",self.get(addr,8))[0]
        return gp,fp
    def _fmt_va(self, fmt, gp, fp):
        out=""; i=0
        while i < len(fmt):
            c=fmt[i]
            if c!="%": out+=c; i+=1; continue
            if i+1<len(fmt) and fmt[i+1]=="%": out+="%"; i+=2; continue
            j=i+1
            while j<len(fmt) and fmt[j] in "-+ #0": j+=1
            width=None
            ws=""
            while j<len(fmt) and (fmt[j].isdigit() or fmt[j]=="*"): ws+=fmt[j]; j+=1
            if ws.isdigit(): width=int(ws)
            prec=None
            if j<len(fmt) and fmt[j]==".":
                j+=1; ps=""
                while j<len(fmt) and fmt[j].isdigit(): ps+=fmt[j]; j+=1
                prec=int(ps) if ps else 0
            ll=False
            while j<len(fmt) and fmt[j] in "hlLqztj": ll=True; j+=1
            if j>=len(fmt): out+="%"; break
            conv=fmt[j]; j+=1
            if conv in "diuoxX":
                v=gp()
                if conv in "di":
                    vv=v-(2**64) if v>=2**63 else v
                    if not ll: vv=((vv+2**31)%2**32)-2**31
                    txt=str(vv)
                elif conv=="u": txt=str(v if ll else v&0xffffffff)
                elif conv=="x": txt=format(v if ll else v&0xffffffff,"x")
                elif conv=="X": txt=format(v if ll else v&0xffffffff,"X")
                elif conv=="o": txt=format(v,"o")
                else: txt=str(v)
                if prec is not None and conv in "diuoxX" and not txt.startswith("-"): txt=txt.rjust(prec,"0")
                if width is not None: txt=txt.rjust(width)
                out+=txt
            elif conv in "fFgGeE":
                import struct as _st
                v=_st.unpack("<d",_st.pack("<Q",fp()))[0]
                spec=f".{prec if prec is not None else 6}{conv.lower() if conv in 'fF' else conv}"
                try: txt=format(v,spec)
                except Exception: txt=str(v)
                if width is not None: txt=txt.rjust(width)
                out+=txt
            elif conv=="s":
                ptr=gp(); out+=self.cstr(ptr).decode("utf-8","replace") if ptr else "(null)"
            elif conv=="c":
                out+=chr(gp()&0xff)
            elif conv=="p":
                out+=hex(gp())
            else:
                out+="%"+conv
            i=j
        return out
    def imp___vsprintf_chk(self):
        dst,fmt,ap=self.arg(0),self.cstr(self.arg(3)).decode("utf-8","replace"),self.arg(4)
        gp,fp=self._va_reader(ap); txt=self._fmt_va(fmt,gp,fp)
        self.put(dst,txt.encode()+b"\0"); self.setret(len(txt))
    def imp___vsnprintf_chk(self):
        dst,maxlen,fmt,ap=self.arg(0),self.arg(1),self.cstr(self.arg(4)).decode("utf-8","replace"),self.arg(5)
        gp,fp=self._va_reader(ap); txt=self._fmt_va(fmt,gp,fp); b=txt.encode()
        if maxlen>0: self.put(dst,b[:maxlen-1]+b"\0")
        self.setret(len(b))
    def imp_vsnprintf(self):
        dst,size,fmt,ap=self.arg(0),self.arg(1),self.cstr(self.arg(2)).decode("utf-8","replace"),self.arg(3)
        gp,fp=self._va_reader(ap); txt=self._fmt_va(fmt,gp,fp); b=txt.encode()
        if size>0: self.put(dst,b[:size-1]+b"\0")
        self.setret(len(b))
    def imp_vsprintf(self):
        dst,fmt,ap=self.arg(0),self.cstr(self.arg(1)).decode("utf-8","replace"),self.arg(2)
        gp,fp=self._va_reader(ap); txt=self._fmt_va(fmt,gp,fp)
        self.put(dst,txt.encode()+b"\0"); self.setret(len(txt))
    imp_printf=imp___vsnprintf_chk
    imp_fprintf=imp___vsnprintf_chk

    def _fmt(self, fmt, intregs, fpregs):
        out=""; i=0; ri=0; fi=0
        while i < len(fmt):
            c=fmt[i]
            if c!="%": out+=c; i+=1; continue
            if i+1<len(fmt) and fmt[i+1]=="%": out+="%"; i+=2; continue
            j=i+1
            while j<len(fmt) and fmt[j] in "-+ #0": j+=1
            while j<len(fmt) and (fmt[j].isdigit() or fmt[j]=="*"): j+=1
            prec=None
            if j<len(fmt) and fmt[j]==".":
                j+=1; ps=""
                while j<len(fmt) and fmt[j].isdigit(): ps+=fmt[j]; j+=1
                prec=int(ps) if ps else 0
            while j<len(fmt) and fmt[j] in "hlLqztj": j+=1
            if j>=len(fmt): out+="%"; break
            conv=fmt[j]; j+=1
            if conv in "diuoxX":
                v=intregs[ri] if ri<len(intregs) else 0; ri+=1
                if conv in "di":
                    v=v-(2**64) if v>=2**63 else v
                    v=((v+2**31)%2**32)-2**31
                    out+=str(v)
                elif conv=="u": out+=str(v & 0xffffffff)
                elif conv=="x": out+=format(v & 0xffffffff, "x")
                elif conv=="X": out+=format(v & 0xffffffff, "X")
                elif conv=="o": out+=format(v & 0o37777777777, "o")
            elif conv in "fFgGeE":
                bits=fpregs[fi] if fi<len(fpregs) else 0; fi+=1
                import struct as _st
                v=_st.unpack("<d", _st.pack("<Q", bits & (2**64-1)))[0]
                spec=f".{prec if prec is not None else 6}{conv.lower() if conv in 'fF' else conv}"
                try: out+=format(v, spec)
                except Exception: out+=str(v)
            elif conv=="s":
                ptr=intregs[ri] if ri<len(intregs) else 0; ri+=1
                out+=self.cstr(ptr).decode("utf-8","replace") if ptr else "(null)"
            elif conv=="c":
                v=intregs[ri] if ri<len(intregs) else 0; ri+=1
                out+=chr(v&0xff)
            elif conv=="p":
                v=intregs[ri] if ri<len(intregs) else 0; ri+=1
                out+=hex(v)
            else:
                out+="%"+conv
            i=j
        return out
    def _vregs(self, start_x):
        return [self.arg(i) for i in range(start_x,8)]
    def _fregs(self):
        regs=[UC_ARM64_REG_D0,UC_ARM64_REG_D1,UC_ARM64_REG_D2,UC_ARM64_REG_D3,UC_ARM64_REG_D4,UC_ARM64_REG_D5,UC_ARM64_REG_D6,UC_ARM64_REG_D7]
        vals=[]
        for r in regs:
            try: vals.append(self.uc.reg_read(r))
            except Exception: vals.append(0)
        return vals
    def imp_sprintf(self):
        dst=self.arg(0); fmt=self.cstr(self.arg(1)).decode("utf-8","replace")
        txt=self._fmt(fmt,self._vregs(2),self._fregs()); b=txt.encode()+b"\0"; self.put(dst,b); self.setret(len(txt))
    imp___sprintf_chk=imp_sprintf
    def imp_snprintf(self):
        dst,size,fmt=self.arg(0),self.arg(1),self.cstr(self.arg(2)).decode("utf-8","replace")
        txt=self._fmt(fmt,self._vregs(3),self._fregs()); b=txt.encode()
        if size>0: self.put(dst,b[:size-1]+b"\0")
        self.setret(len(b))

    def imp___stack_chk_fail(self): raise RuntimeError("stack_chk_fail")
    def imp_abort(self): raise RuntimeError("abort() called")
    imp___assert2=imp_abort
    def imp___cxa_atexit(self): self.setret(0)
    def imp___register_atfork(self): self.setret(0)
    def imp___errno(self):
        p=self.alloc(8); self.setret(p)
    def imp___system_property_get(self):
        dst=self.arg(1); self.put(dst,b"\0"); self.setret(0)
    def imp_pthread_mutex_lock(self): self.setret(0)
    def imp_pthread_mutex_unlock(self): self.setret(0)
    def imp_pthread_mutex_init(self): self.setret(0)
    def imp_pthread_once(self):
        # call init routine in arg2
        once=self.arg(1); fn=self.arg(2)
        if fn:
            self.call(fn,[],max_insns=5_000_000)
        self.setret(0)
