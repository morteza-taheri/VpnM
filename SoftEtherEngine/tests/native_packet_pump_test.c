#include "VLanAndroidPacketPump.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

typedef struct Block { int id; size_t size; unsigned char data[16]; int frees; } Block;
typedef struct Fake {
 Block *q4[8], *q6[8]; int n4, n6, i4, i6;
 long results[16]; int errors[16], nw, wi;
 int writes, dequeues4, dequeues6, releases;
 int last_fd; size_t last_len; unsigned char last_data[16]; unsigned char write_first_bytes[16];
} Fake;
static void *b4(void *p){ Fake*f=p; f->dequeues4++; return f->i4<f->n4?f->q4[f->i4++]:NULL; }
static void *b6(void *p){ Fake*f=p; f->dequeues6++; return f->i6<f->n6?f->q6[f->i6++]:NULL; }
static size_t bs(void*p,void*b){(void)p;return ((Block*)b)->size;}
static const unsigned char *bd(void*p,void*b){(void)p;return ((Block*)b)->data;}
static void rel(void*p,void*b){Fake*f=p;Block*x=b;x->frees++;f->releases++;}
static long wr(void*p,int fd,const unsigned char*d,size_t n){
 Fake*f=p;int k=f->wi++;long r=f->results[k];f->writes++;f->last_fd=fd;f->last_len=n;
 if(r>0){size_t z=(size_t)r;if(z>n)z=n;memcpy(f->last_data,d,z);if(f->writes<=16)f->write_first_bytes[f->writes-1]=d[0];}
 errno=f->errors[k];return r;
}
static const VpnmPacketPumpOps ops={b4,b6,bs,bd,rel,wr};
static Block mk(int id,size_t n){Block b;memset(&b,0,sizeof(b));b.id=id;b.size=n;memset(b.data,id,sizeof(b.data));return b;}
#define CHECK(x) do { if(!(x)){fprintf(stderr,"FAIL %s:%d: %s\n",__FILE__,__LINE__,#x);return 1;} } while(0)
static int test_full_ipv4(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(1,4);f.q4[0]=&a;f.n4=1;f.results[0]=4;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,7,1)==VPNM_PACKET_PUMP_EMPTY);CHECK(a.frees==1&&f.dequeues4==2&&f.writes==1&&s.pending==NULL);return 0;}
static int test_ipv6_and_preference(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(2,2);f.q6[0]=&a;f.n6=1;f.results[0]=2;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,4,1)==VPNM_PACKET_PUMP_EMPTY);CHECK(f.dequeues4==2&&f.dequeues6==2&&a.frees==1);return 0;}
static int test_zero(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(3,0);f.q4[0]=&a;f.n4=1;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,4,1)==VPNM_PACKET_PUMP_EMPTY);CHECK(a.frees==1&&f.writes==0);return 0;}
static int test_short_eagain_resume(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(4,6);f.q4[0]=&a;f.n4=1;f.results[0]=2;f.results[1]=-1;f.errors[1]=EAGAIN;f.results[2]=4;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,9,1)==VPNM_PACKET_PUMP_BLOCKED);CHECK(s.pending==&a&&s.offset==2&&a.frees==0);
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,9,1)==VPNM_PACKET_PUMP_EMPTY);CHECK(a.frees==1&&s.pending==NULL&&f.last_len==4&&f.last_data[0]==4);return 0;}
static int test_eintr(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(5,3);f.q4[0]=&a;f.n4=1;f.results[0]=-1;f.errors[0]=EINTR;f.results[1]=3;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,5,1)==VPNM_PACKET_PUMP_EMPTY);CHECK(f.writes==2&&a.frees==1);return 0;}
static int test_fatal_then_detach(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(6,3);f.q4[0]=&a;f.n4=1;f.results[0]=-1;f.errors[0]=EIO;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,5,1)==VPNM_PACKET_PUMP_FATAL);CHECK(s.pending==&a&&a.frees==0);
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,-1,1)==VPNM_PACKET_PUMP_DETACHED);CHECK(a.frees==1&&s.pending==NULL&&s.offset==0);return 0;}
static int test_exit_cleanup_contract(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(7,3);s.pending=&a;s.offset=1;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,-1,1)==VPNM_PACKET_PUMP_DETACHED);CHECK(a.frees==1&&s.pending==NULL&&s.offset==0);return 0;}

static int test_ipv4_preference_burst(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(11,1),b=mk(12,1),c=mk(13,1),d=mk(14,1),v6=mk(15,1);
 f.q4[0]=&a;f.q4[1]=&b;f.q4[2]=&c;f.q4[3]=&d;f.n4=4;f.q6[0]=&v6;f.n6=1;
 for(int i=0;i<5;i++)f.results[i]=1;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,8,1)==VPNM_PACKET_PUMP_EMPTY);
 CHECK(f.writes==5&&f.write_first_bytes[0]==11&&f.write_first_bytes[1]==12&&f.write_first_bytes[2]==13&&f.write_first_bytes[3]==14&&f.write_first_bytes[4]==15);
 CHECK(a.frees==1&&b.frees==1&&c.frees==1&&d.frees==1&&v6.frees==1);return 0;}
static int test_ipv6_on_ipv4_gap(void){Fake f={0};VpnmPacketPumpState s={0};Block later4=mk(21,1),v6=mk(22,1);
 f.q4[0]=NULL;f.q4[1]=&later4;f.n4=2;f.q6[0]=&v6;f.n6=1;f.results[0]=1;f.results[1]=1;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,8,1)==VPNM_PACKET_PUMP_EMPTY);
 CHECK(f.writes==2&&f.write_first_bytes[0]==22&&f.write_first_bytes[1]==21);
 CHECK(v6.frees==1&&later4.frees==1);return 0;}
static int test_zero_write_is_fatal_then_detach(void){Fake f={0};VpnmPacketPumpState s={0};Block a=mk(23,2);f.q4[0]=&a;f.n4=1;f.results[0]=0;
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,8,1)==VPNM_PACKET_PUMP_FATAL);CHECK(s.pending==&a&&a.frees==0);
 CHECK(VpnmPacketPumpDrain(&s,&ops,&f,-1,1)==VPNM_PACKET_PUMP_DETACHED);CHECK(a.frees==1&&s.pending==NULL);return 0;}
\nint main(void){
 CHECK(test_full_ipv4()==0);CHECK(test_ipv6_and_preference()==0);CHECK(test_zero()==0);
 CHECK(test_short_eagain_resume()==0);CHECK(test_eintr()==0);CHECK(test_fatal_then_detach()==0);CHECK(test_exit_cleanup_contract()==0);\n CHECK(test_ipv4_preference_burst()==0);CHECK(test_ipv6_on_ipv4_gap()==0);CHECK(test_zero_write_is_fatal_then_detach()==0);
 puts("packet-pump native harness: 10/10 PASS");return 0;
}
