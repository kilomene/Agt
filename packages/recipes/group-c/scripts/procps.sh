#!/bin/bash
set -e
source $HOME/workspace/agt-termux-scale/group-c/common.sh
extract procps-ng-4.0.4.tar.xz procps-src
# bionic patches: FLT_MIN is a float.h macro on bionic/clang but a token name in ps;
# fopencookie/cookie_io_functions_t do not exist on bionic, funopen does.
python3 - <<'PYEOF'
import re
f='src/ps/common.h'; s=open(f).read()
if '#undef FLT_MIN' not in s:
    s=s.replace('#define PIDSITEMS', '#undef FLT_MIN\n#define PIDSITEMS',1)
    open(f,'w').write(s)
f='library/pids.c'; lines=open(f).read().splitlines(True)
if '#undef FLT_MIN' not in ''.join(lines):
    idx=max(i for i,l in enumerate(lines[:90]) if l.startswith('#include'))
    lines.insert(idx+1,'#undef FLT_MIN\n'); open(f,'w').write(''.join(lines))
f='src/w.c'; s=open(f).read()
s=s.replace('IN6_IS_ADDR_V4MAPPED(&ut_addr_v6)','IN6_IS_ADDR_V4MAPPED((struct in6_addr *)&ut_addr_v6)')
open(f,'w').write(s)
f='library/include/procps-private.h'; s=open(f).read()
if 'procps_qsort_r' not in s:
    shim="#include <stdlib.h>\n#include <stddef.h>\n#if defined(__ANDROID__)\nstatic _Thread_local int (*procps_qsort_r_cmp)(const void *, const void *, void *);\nstatic _Thread_local void *procps_qsort_r_arg;\nstatic int procps_qsort_r_tramp(const void *a, const void *b) { return procps_qsort_r_cmp(a, b, procps_qsort_r_arg); }\nstatic void procps_qsort_r(void *base, size_t n, size_t sz, int (*cmp)(const void *, const void *, void *), void *arg) { procps_qsort_r_cmp = cmp; procps_qsort_r_arg = arg; qsort(base, n, sz, procps_qsort_r_tramp); }\n#define qsort_r procps_qsort_r\n#endif\n"
    s=s.replace('#endif', shim+'#endif',1) if False else s.rsplit('#endif',1)[0]+shim+'#endif\n'
    open(f,'w').write(s)

f='src/sysctl.c'; s=open(f).read()
if 'procps_glob' not in s:
    code = """
#include <fnmatch.h>\n#include <limits.h>\n#include <stdlib.h>\n#include <string.h>\n#include <sys/stat.h>
/* bionic glob() is API 28; minimal shim for API 26 (absolute patterns, magic components) */
static char **pg_list; static size_t pg_n, pg_cap;
static void pg_add(const char *path){ if(pg_n+2>pg_cap){pg_cap=pg_cap?pg_cap*2:16; pg_list=realloc(pg_list,pg_cap*sizeof(char*));} pg_list[pg_n++]=strdup(path); pg_list[pg_n]=NULL; }
static int pg_magic(const char *c){ return strpbrk(c,"*?[")!=NULL; }
static void pg_walk(char *dir, char **comps){
  if(!*comps){ struct stat st; if(stat(dir,&st)==0) pg_add(dir); return; }
  if(pg_magic(*comps)){
    DIR *d=opendir(dir[0]?dir:"."); if(!d) return; struct dirent *e;
    while((e=readdir(d))){ if(e->d_name[0]=='.' && (*comps)[0]!='.') continue;
      if(fnmatch(*comps,e->d_name,0)==0){ char buf[PATH_MAX]; snprintf(buf,sizeof buf,"%s/%s",dir,e->d_name); pg_walk(buf,comps+1); } }
    closedir(d);
  } else { char buf[PATH_MAX]; snprintf(buf,sizeof buf,"%s/%s",dir,*comps); pg_walk(buf,comps+1); }
}
static int pg_cmp(const void *a,const void *b){ return strcmp(*(char *const *)a,*(char *const *)b); }
static int procps_glob(const char *pat,int flags,int (*errfn)(const char*,int),glob_t *g){
  (void)flags;(void)errfn; pg_list=NULL;pg_n=0;pg_cap=0;
  char *copy=strdup(pat); char *comps[128]; int n=0; char *save=NULL;
  for(char *t=strtok_r(copy,"/",&save); t && n<127; t=strtok_r(NULL,"/",&save)) comps[n++]=t;
  comps[n]=NULL; pg_walk(pat[0]=='/'?"":".",comps); free(copy);
  if(!pg_list){ pg_list=calloc(1,sizeof(char*)); }
  qsort(pg_list,pg_n,sizeof(char*),pg_cmp);
  g->gl_pathc=pg_n; g->gl_matchc=pg_n; g->gl_offs=0; g->gl_flags=flags; g->gl_pathv=pg_list;
  return pg_n?0:GLOB_NOMATCH;
}
static void procps_globfree(glob_t *g){ for(size_t i=0;i<g->gl_pathc;i++) free(g->gl_pathv[i]); free(g->gl_pathv); g->gl_pathv=NULL; g->gl_pathc=0; }
#define glob procps_glob
#define globfree procps_globfree
"""
    s=s.replace('#include <glob.h>','#include <glob.h>'+code,1)
    open(f,'w').write(s)

f='library/include/procps-private.h'; s=open(f).read()
if 'procps_hcreate_r' not in s:
    shim = """
#include <search.h>
#include <string.h>
#include <errno.h>
/* bionic hsearch_r family and strverscmp are API 28; shims for API 26 */
struct procps_htab { size_t cap; ENTRY *entries; };
static inline int procps_hcreate_r(size_t n, struct hsearch_data *tab){
  size_t cap=16; while(cap < n*2) cap <<= 1;
  struct procps_htab *h = malloc(sizeof(*h)); if(!h) return 0;
  h->cap=cap; h->entries=calloc(cap,sizeof(ENTRY)); if(!h->entries){free(h);return 0;}
  tab->__hsearch=(struct __hsearch *)h; return 1;
}
static inline int procps_hsearch_r(ENTRY e, ACTION action, ENTRY **result, struct hsearch_data *tab){
  struct procps_htab *h=(struct procps_htab *)tab->__hsearch; if(!h){*result=NULL;return 0;}
  unsigned long hash=5381; for(const unsigned char *p=(const unsigned char *)e.key; *p; p++) hash=hash*33+*p;
  size_t i=hash & (h->cap-1);
  for(size_t k=0;k<h->cap;k++){ ENTRY *cur=&h->entries[(i+k)&(h->cap-1)];
    if(!cur->key){ if(action==ENTER){ *cur=e; *result=cur; return 1; } *result=NULL; errno=ESRCH; return 0; }
    if(strcmp(cur->key,e.key)==0){ *result=cur; return 1; } }
  *result=NULL; errno=ENOMEM; return 0;
}
static inline void procps_hdestroy_r(struct hsearch_data *tab){
  struct procps_htab *h=(struct procps_htab *)tab->__hsearch; if(h){free(h->entries);free(h);} tab->__hsearch=NULL;
}
#define hcreate_r procps_hcreate_r
#define hsearch_r procps_hsearch_r
#define hdestroy_r procps_hdestroy_r
static inline int procps_strverscmp(const char *a, const char *b){
  while(*a && *b){
    if(*a>='0' && *a<='9' && *b>='0' && *b<='9'){
      const char *as=a,*bs=b; while(*a=='0')a++; while(*b=='0')b++;
      const char *ae=a,*be=b; while(*ae>='0'&&*ae<='9')ae++; while(*be>='0'&&*be<='9')be++;
      if(ae-a != be-b) return (ae-a < be-b) ? -1 : 1;
      int c=strncmp(a,b,ae-a); if(c) return c;
      if(as!=a || bs!=b){ /* leading zeros: more zeros sorts first */ if(a-as != b-bs) return (a-as > b-bs) ? -1 : 1; }
      a=ae; b=be; continue;
    }
    if(*a != *b) return (unsigned char)*a - (unsigned char)*b;
    a++; b++;
  }
  return (unsigned char)*a - (unsigned char)*b;
}
#define strverscmp procps_strverscmp
"""
    s=s.rsplit('#endif',1)[0]+shim+'#endif\n'
    open(f,'w').write(s)
f='local/procio.c'; s=open(f).read()
s=re.sub(r'__extension__\nstatic cookie_io_functions_t procio = \{[^}]+\};','',s)
s=s.replace('handle = fopencookie(cookie, mode, procio);',
 'handle = funopen(cookie, (int (*)(void *, char *, int))proc_read, (int (*)(void *, const char *, int))proc_write, NULL, proc_close);')
open(f,'w').write(s)
PYEOF
export CFLAGS="$CFLAGS -Wno-error=implicit-function-declaration -Wno-error=int-conversion"
./configure --host=aarch64-linux-android --prefix=$PREFIX \
  --disable-nls --without-systemd --disable-rpath \
  --enable-watch --enable-top --enable-ps --enable-kill --enable-pgrep --enable-slabtop ac_cv_func_malloc_0_nonnull=yes ac_cv_func_realloc_0_nonnull=yes ac_cv_func_strverscmp=no 2>&1 | tail -40
make -j4
rm -rf $WORK/build/procps-install
make install DESTDIR=$WORK/build/procps-install
finalize procps $WORK/build/procps-src COPYING COPYING.LGPL-2.1
ls $WORK/stage/procps/usr/bin $WORK/stage/procps/usr/lib 2>/dev/null
