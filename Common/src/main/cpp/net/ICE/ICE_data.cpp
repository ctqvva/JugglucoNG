/*      This file is part of Juggluco, an Android app to receive and display         */
/*      glucose values from Freestyle Libre 2, Libre 3, Dexcom G7/ONE+,              */
/*      Sibionics GS1Sb and Accu-Chek SmartGuide sensors.                            */
/*                                                                                   */
/*      Copyright (C) 2021 Jaap Korthals Altes <jaapkorthalsaltes@gmail.com>         */
/*                                                                                   */
/*      Juggluco is free software: you can redistribute it and/or modify             */
/*      it under the terms of the GNU General Public License as published            */
/*      by the Free Software Foundation, either version 3 of the License, or         */
/*      (at your option) any later version.                                          */
/*                                                                                   */
/*      Juggluco is distributed in the hope that it will be useful, but              */
/*      WITHOUT ANY WARRANTY; without even the implied warranty of                   */
/*      MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.                         */
/*      See the GNU General Public License for more details.                         */
/*                                                                                   */
/*      You should have received a copy of the GNU General Public License            */
/*      along with Juggluco. If not, see <https://www.gnu.org/licenses/>.            */
/*                                                                                   */
/*      Fri Nov 21 11:08:14 CET 2025                                                 */
#include <unistd.h>
#include "ICEConnect.hpp"
#include "ICE_data.hpp"
#define LOGGERICE(...) LOGGER("ICE: " __VA_ARGS__)
#define LOGARICE(...) LOGAR("ICE: " __VA_ARGS__)
static uint32_t getRelMsec(uint32_t starttime) {
            struct timeval tv;
            gettimeofday(&tv, nullptr);
            return ((tv.tv_sec-starttime)*10000+tv.tv_usec/100);
            }

bool idSmallerOrEqual(uint16_t prev, uint16_t next) {
    if(prev<=next) {
        return (next-prev)<500;
        }
    else {
        return (prev-next)> (UINT16_MAX-500);
        }
    }
bool isNext(uint16_t prev, uint16_t next) {
    return (next==(prev+1))||(prev==UINT16_MAX&&next==0);
    }
bool setNext(uint16_t &prev, uint16_t next) {
    if(isNext(prev,next)) {
        LOGGERICEWIRE("setNext prev=%d set to next=%d\n",prev,next);
        prev=next;
        return true;
        }
    LOGGERICEWIRE("setNext prev=%d not followed by next=%d\n",prev,next);
     return false;
     }
#ifdef JACOBSON
static constexpr const int timesRTO=1;
void ICE_data::setRTO(int RTT) {
    static constexpr const  double α = 0.125;
    static constexpr const  double  β = 0.25;
    static constexpr const  double  K = 4;
    int preRTO;
    if(SRTT==0.0) {
        SRTT = RTT;
        RTTVAR = RTT *.5;
        preRTO = std::round(RTT + K * RTTVAR);
        }
   else {
        RTTVAR = (1 - β) * RTTVAR + β * fabs(SRTT - RTT);
        SRTT   = (1 - α) * SRTT   + α * RTT;
        preRTO    = std::round(SRTT +  K * RTTVAR);
        }
//    RTO=preRTO*30+150;
//    RTO=preRTO+3054;
//    RTO=preRTO+1950;
     RTO=preRTO+1000;
//     if(RTO>100000) RTO=100000;
    }
#else
static constexpr const int timesRTO=1;
#ifdef P99
void ICE_data::setRTO(int RTT) {
    struct FUNC {
        static int getPercentile(int *data, int len,double perc) {
            int sorted[len];
            std::copy_n(data,len,sorted);
            std::sort(sorted,sorted+len);
            return sorted[(int)(perc*len)];
            }
          };
    rtts[rttiter++%maxrtt]=RTT;
    int rttlen=std::min(rttiter,maxrtt);
    RTO=FUNC::getPercentile(rtts,rttlen,.99)+100;
    }
#else
void ICE_data::setRTO(int rtt) {
    if(high.past>150) {
        high=nexthigh;
        nexthigh.RTT=rtt;
        nexthigh.past=0;
        ++high.past;
        }
     else  {
           if(rtt>high.RTT) {
                high.RTT=rtt;
                high.past=0;
                ++nexthigh.past;
                }
            else {
                ++high.past;
                if(rtt>nexthigh.RTT) {
                    nexthigh.RTT=rtt;
                    nexthigh.past=0;
                    }
                 else {
                    ++nexthigh.past;
                    }

                }
            }
    RTO=high.RTT+150;
    }
#endif
#endif
void ICE_data::ackeddata(juice_agent_t *agent,udp_header  *head) {
      // libjuice invokes this callback while holding its connection mutex. Keep
      // all acknowledgement state under sendMutex, but never take the inverse
      // path by calling juice_send() while sendMutex is held (see senddata()).
      std::lock_guard<std::mutex> sendLock(sendMutex);
      int index=head->index;
      if(head->trans_id==send_trans_id) {
          if(index<0||index>=acknowledged.size()) {
            LOGGERICE("ackeddata (%d ERROR received ack for index %d\n",side,index);
             return;
             }
          uint32_t rel_msec=getRelMsec(starttime) ;
          int RTT=rel_msec-head->rel_msec;
          acknowledged[index]=true;
          [[maybe_unused]] const auto oldRTO=RTO;
          setRTO(RTT);
          if(head->fin) {
            ++nextAck;
            ++send_trans_id;
            {
            std::lock_guard<std::mutex> sendWindowLock(doSendMutex);
            doSend=false;
            }
            LOGGERICEWIRE("ackeddata: last ack ++send_trans_id=%d\n",send_trans_id);
            lastAcked=true;
            sendCond.notify_one();
            }
          else {
              while(acknowledged[nextAck])
                ++nextAck;
              if(nextAck==lastpacket) {
                     sentAck=true;
                     sendCond.notify_one();
                    }
               /*
              else {
                  int previndex=index-1;
                  if(previndex>=0&&!acknowledged[previndex]) {
                        if(sendbuf&&sendsize) {
                            LOGGERICE("resend previous index=%d\n",previndex);
                            sendpacket(agent,head->trans_id,sendbuf,sendsize,previndex, starttime);
                            }
                      }
                  } */
               }
          LOGGERICEWIRE("ackeddata: %d trans_id=%d received acknowledgement for %d old RTO=%d  RTT=%d new RTO=%d\n",side,head->trans_id,index,oldRTO,RTT,RTO);
          }
     else {
          LOGGERICEWIRE("ackeddata: %d received acknowledgement for %d for different trans_id %d != %d\n",side,index,head->trans_id,send_trans_id);
          }
    }
void ICE_data::on_recv(juice_agent_t *agent, const char *data, size_t size,int allindex) {
   udp_header  *head=const_cast<udp_header *>(reinterpret_cast<const udp_header *>(data));
   switch(head->com) {
        case START: {
            ICEConnect *con=owner;
            if(!con||!con->isCurrentAgent(agent)) {
                LOGGERICE("allindex=%d on_recv START, but agent is no longer current\n",allindex);
                return;
                }
          if(head->ack) {
                con->start_ack=true;
                LOGGERICE("on_recv START acknowledged allindex=%d\n",allindex);
                }
           else {
                 head->ack=true;
                 if(!sendRetry(agent, data,sizeof(udp_header))) {
                       LOGGERICE("on_recv START allindex=%d, but error\n",allindex);
                       }
                 else
                    LOGGERICE("on_recv START allindex=%d\n",allindex);
                if(!con->other_started) {
                    con->other_started=true;
                    if(!con->start_ack) {
                            std::thread th{&ICE_data::sendStart,this,agent,con};
                            th.detach();
                            }
                     }
                }
           if(con->other_started&&con->start_ack) {
                   LOGGERICE("startSending.clear()  allindex=%d\n",allindex);
                    con->startSending.clear();
                    con->startSending.notify_all();
                 }
                };break;
        case ASK: {
            if(shutdown) {
                LOGGERICE("on_rev: side=%d ASK, but shutdown\n",side);
                if(!sendShutdown) 
                       sendshutDown(agent);
                return;
            }
            if(!head->ack) {
                bool acceptedTransaction;
                bool implicitlyAcknowledgedPrevious=false;
                [[maybe_unused]] uint16_t currentSendTransaction;
                {
                std::lock_guard<std::mutex> sendLock(sendMutex);
                acceptedTransaction=head->trans_id==send_trans_id;
                if(!acceptedTransaction&&setNext(send_trans_id,head->trans_id)) {
                    // The receiver can ask for transaction N+1 before the final
                    // acknowledgement for N arrives. Its request proves that it
                    // received N completely, so release the sender waiting on N
                    // before servicing N+1.
                    lastAcked=true;
                    sendCond.notify_one();
                    implicitlyAcknowledgedPrevious=true;
                    acceptedTransaction=true;
                    }
                currentSendTransaction=send_trans_id;
                }
                if(acceptedTransaction) {
                    if(implicitlyAcknowledgedPrevious)
                        LOGGERICEWIRE("on_recv ASK trans_id=%d implicitly acknowledged previous transaction\n",head->trans_id);
                    LOGGERICEWIRE("on_recv allindex=%d side=%d ASK trans_id=%d same as send_trans_id\n",allindex,side,head->trans_id);
                    head->ack=true;
                    if(!sendWithError(agent, data,sizeof(udp_header))) {
                            return;
                            }
                   // doSend.release();
                    //doSend.clear();
                    //doSend.notify_all();
                    {
                        std::lock_guard<std::mutex> lck(doSendMutex);
                        doSend=true;
                        doSendCond.notify_one();                        
                    
                    }
                    LOGGERICEWIRE("on_recv ASK allindex=%d side=%d doSend(%p).release()\n",allindex,side,&doSend);

                    }
                 else
                    LOGGERICEWIRE("on_recv side=%d ASK trans_id=%d != send_trans_id=%d\n",side,head->trans_id,currentSendTransaction);
                return;
                }
         else {
            if(head->trans_id==receive_trans_id) {
                LOGGERICEWIRE("on_recv allindex=%d side=%d ASK acknowledged trans_id=%d same as receive_trans_id\n",allindex,side,head->trans_id);
                askedData=true;
                }
          else
                LOGGERICEWIRE("on_recv side=%d ASK acknowledged trans_id=%d != receive_trans_id=%d\n",side,head->trans_id,receive_trans_id);
            }
         };break;
       case SHUTDOWN: {
            sendShutdown=true;
            if(!head->ack) {
                head->ack=true;
                if(!sendWithError(agent, data,sizeof(udp_header))) {
                       return;
                       }
                setshutdown();
                LOGGERICE("allindex= %d side=%d received shutdown\n",allindex,side);
                }
            else {
                LOGGERICE("allindex=%d side=%d  shutdown acknowledged\n",allindex,side);
                }
            };break;
       case END: {
            if(!head->ack) {
                head->ack=true;
                if(!sendWithError(agent, data,sizeof(udp_header))) {
                       return;
                       }
                LOGGERICE("%d received END\n",side);
                if(ICEConnect *con=owner) {
                        con->endConnectionHere();
                        }
                
                }
            else {
                LOGGERICE("%d  END acknowledged\n",side);
                sendStop=true;
                }
            };break;
       case DATA: {
           int index=head->index;
            if(shutdown) {
                LOGGERICE("on_recv side=%d: DATA index %d,but shutdown\n",side,index);
                if(!sendShutdown) 
                    sendshutDown(agent);
                return ;
                }
           if(!head->ack) {
              if(idSmallerOrEqual( head->trans_id,receive_trans_id)) {
                  head->ack=true;
                  if(!sendWithError(agent, data,sizeof(udp_header))) {
                           return;
                           }
                  if(head->trans_id==receive_trans_id) {
                    askedData=true;
                    LOGGERICEWIRE("trans_id=%d side=%d received packet %d\n",head->trans_id,side,index);
                    if(index<acknowledged.size()) {
                        const char *input=data+sizeof(udp_header);
                        int  inputlen=size-sizeof(udp_header);
                        int pos= index*dataunit;
                        LOGGERICEWIRE("%d index %d wrote %d-%d\n",side,index,pos,pos+inputlen);
                        databuf.place(pos,input,inputlen);
                        if(head->fin) {
                            handledata(pos+inputlen);
                            ++receive_trans_id;
                            LOGGERICEWIRE("%d on_recv: final packet received, handle data ++receive_trans_id =%d\n",side,receive_trans_id);
                            
                            }
                        }
                    else {
                        LOGGERICE("%d received DATA packet with invalid index %d\n",side,index);
                        }
                     return;
                      }
                   }
                LOGGERICEWIRE("%d received packet %d with different id=%d\n",side,index,head->trans_id);
                return;
                }
         else {
                ackeddata(agent,head);
                return;
              }
        };break;
    };
  }

bool ICE_data::sendRetry(juice_agent_t *agent,const char *data, int len) {
        switch(juice_send(agent, data,len)) {
            case JUICE_ERR_SUCCESS: return true;
            case JUICE_ERR_FAILED: 
                    break;
            case JUICE_ERR_AGAIN:
                    usleep(1000);
                    return juice_send(agent, data,len)==JUICE_ERR_SUCCESS;
            default: break;
            };
        return false;
        }
bool ICE_data::sendWithError(juice_agent_t *agent,const char *data, int len) {
        if(ICE_data::sendRetry(agent,data,  len))  {
            LOGGERICEWIRE("allindex=%d sendWithError success\n",allindex);
            return true;
            }
        ICEConnect *con=owner;
        con->endConnectionHere(); 
        LOGGER("allindex=%d sendWithError failed\n",allindex);
        return false;
        }
void ICE_data::askdata(juice_agent_t *agent) {
        LOGGERICEWIRE("askdata receive_trans_id=%d side=%d RTO=%d\n",receive_trans_id,side,RTO);
        uint32_t rel_msec=getRelMsec(starttime);
        udp_header  head{.rel_msec=rel_msec,.com=ASK,.side=side,.ack=false,.trans_id=receive_trans_id};
        sendWithError( agent, reinterpret_cast<const char *>(&head),sizeof(udp_header));
        }

void ICE_data::sendStart(juice_agent_t *agent,ICEConnect *con) {
       LOGGERICE("sendStart allindex=%d side=%d\n",con->allindex,side);
       const uint64_t generation=con->currentAgentGeneration();
       if(!con->isCurrentAgent(agent,generation)) {
            LOGGERICE("defer sendStart allindex=%d side=%d: agent is no longer current\n",con->allindex,side);
            return;
            }
       const juice_state_t initialState=juice_get_state(agent);
       if(initialState!=JUICE_STATE_CONNECTED&&initialState!=JUICE_STATE_COMPLETED) {
            LOGGERICE("defer sendStart allindex=%d side=%d: state=%s\n",con->allindex,side,juice_state_to_string(initialState));
            return;
            }
       for(int i=0;!con->start_ack&&i<5;++i) {
            if(!con->isCurrentAgent(agent,generation))
                    return;
            uint32_t rel_msec=getRelMsec(starttime);
            udp_header  head{.rel_msec=rel_msec,.com=START,.side=side,.ack=false,.trans_id=send_trans_id};
            if(!sendRetry(agent, reinterpret_cast<const char *>(&head),sizeof(udp_header))) {
                    con->requestReconnectIfCurrent(agent,generation);
                    LOGGERICE("sendStart failed allindex=%d side=%d\n",con->allindex,side);
                    return;
                    }
            usleep(RTO*100);
            };
       LOGGERICE("end sendStart allindex=%d side=%d start_ack=%d\n",con->allindex,side,con->start_ack);
        }

uint32_t ICE_data::sendpacket(juice_agent_t *agent,uint16_t trans_id,const char *totaldata,int totallen,uint16_t index,uint32_t starttime) {
            const int start=index*dataunit;
            int left= totallen-start;
            bool fin;
            int sendsize;
            if(left>dataunit) {
                LOGGERICEWIRE("side=%d trans_id=%d sendpacket send non-final %d\n",side,trans_id,index);
                fin=false;
                sendsize=dataunit;
                }
            else {
                LOGGERICEWIRE("side=%d trans_id=%d sendpacket send final %d\n",side,trans_id,index);
                fin=true;
                sendsize=left;
                }
            alignas(16) char buffer[packetsize];
            uint32_t rel_msec=getRelMsec(starttime);
            *reinterpret_cast<udp_header*>(buffer)={.rel_msec=rel_msec,.com=DATA,.side=side,.fin=fin,.ack=false,.trans_id=trans_id,.index=index};
            memcpy(buffer+sizeof(udp_header), (const char *)totaldata+start,sendsize );
            sendWithError(agent, buffer,sizeof(udp_header)+sendsize);
            return rel_msec;
            }
int ICE_data::senddata(juice_agent_t *agent, const char *data,int len) {
        if(shutdown) {
           LOGGERICE("allindex=%d side=%d: senddata  shutdown 1\n",allindex,side);
           return -1;
           }
        if(!agent) {
           LOGGERICE("allindex=%d side=%d: senddata  agent==null 1\n",allindex,side);
           return -1;
           }
        LOGGERICEWIRE("allindex=%d side=%d senddata doSend(%p).acquire();\n",allindex,side,&doSend);
        static constexpr const int waitsec=30;
        bool readyToSend;
        {
        std::unique_lock<std::mutex> lck(doSendMutex);
        readyToSend=doSendCond.wait_for(
            lck,std::chrono::seconds(waitsec),
            [this] {return doSend||shutdown; });
        }
//        certain_try_acquire(doSend);
        if(shutdown) {
           LOGGERICE("allindex=%d side=%d: senddata  shutdown 2\n",allindex,side);
           return -1;
           }
        if(!agent) {
           LOGGERICE("allindex=%d side=%d: senddata  agent==null 2\n",allindex,side);
           return -1;
           }
        ICEConnect *con=owner;
        if(!con) {
                LOGGERICE("side=%d senddata ICEConnect==null\n",side);
                return -1;
                }
        if(!con->isConnected||!con->isCurrentAgent(agent)) {
                LOGGERICE("allindex=%d side=%d senddata connection changed while waiting\n",allindex,side);
                return -1;
                }
        if(!readyToSend) {
                LOGGERICE("allindex=%d side=%d senddata timed out waiting for peer request\n",allindex,side);
                con->endConnection();
                return -1;
                }
        LOGGERICEWIRE("host=%d side=%d starting send bytes=%d\n",allindex,side,len);
        struct timeval tv;
        gettimeofday(&tv, nullptr);

        uint32_t starttime2=tv.tv_sec,rel_msec;
   //     uint32_t startmsec=tv.tv_usec/100;
        int totalminuslastunits=(len-1)/dataunit;
        unsigned retries=0;
        int trans_id;
        {
        std::lock_guard<std::mutex> lck(sendMutex);
        nextAck=0;
        lastAcked=false;
        sentAck=false;
        trans_id=send_trans_id;
        starttime=starttime2;
        lastpacket=totalminuslastunits;
        bzero(&acknowledged,sizeof(acknowledged)); //only relevant once?
        }
        destruct _{[this]{
                std::lock_guard<std::mutex> lck(sendMutex);
                nextAck=0;
                lastAcked=false;
                sentAck=false;
                lastpacket=-1;
                }};
        if(totalminuslastunits>0) {
            for(int index=0;index<totalminuslastunits; index++) {
                rel_msec= sendpacket(agent, trans_id,data,len, index, starttime2);
                if(shutdown) {
                    LOGGERICE("%d senddata: shutdown 3\n",side);
                    return -1;
                    }
                usleep(10);
                }
             auto now = std::chrono::system_clock::now();
             auto   endwait=now+std::chrono::microseconds(RTO*timesRTO*100);
             while(true) {
                 std::unique_lock<std::mutex> lck( sendMutex);
                 sendCond.wait_until(lck,endwait, [this]{
                           return shutdown|| sentAck;
                           });
                 if(shutdown) {
                        LOGGERICE("%d senddata: shutdown 4\n",side);
                        return -1;
                        }
                  if(sentAck) {
                        break;
                        }
                    else {
                        auto waittime= std::chrono::microseconds(RTO*timesRTO*100);
                        auto newnow = std::chrono::system_clock::now();
                        auto waited=newnow-now;
                        LOGGERICEWIRE("waited=%u msec waittime=%u msec\n",
std::chrono::duration_cast<std::chrono::milliseconds>(waited).count(),
std::chrono::duration_cast<std::chrono::milliseconds>(waittime).count());

                        if(waited>waittime) {
                             if(waited>std::chrono::microseconds(RTO*timesRTO*100*16)) {
                                    LOGGERICE("%d senddata endConnection b\n",side);
                                    lck.unlock();
                                    con->endConnection();
                                    return -1;
                                    }
                             int notack=0;
                             for(int index=nextAck;; ++index) {
                                 if(shutdown) {
                                        LOGGERICE("%d senddata: shutdown 8\n",side);
                                        return -1;
                                        }
                                if(nextAck>index)
                                    index=nextAck;
                                if(index>=totalminuslastunits)
                                    break;
                                if(!acknowledged[index]) {
                                        ++notack;
                                        ++retries;
                                        LOGGERICEWIRE("side=%d trans_id %d senddata packet %d not acknowledged\n",side,trans_id,index);
                                        // libjuice holds its connection mutex while
                                        // delivering acknowledgements. Release our
                                        // acknowledgement mutex before entering it,
                                        // otherwise TURN traffic can deadlock the two
                                        // threads in opposite lock order.
                                        lck.unlock();
                                        rel_msec= sendpacket(agent, trans_id,data,len, index, starttime2);
                                        lck.lock();
                                        if(shutdown) {
                                            LOGGERICE("%d senddata: shutdown 3\n",side);
                                            return -1;
                                            }
                                        }

                                 auto newwait= std::chrono::microseconds(RTO*timesRTO*100);
                                 auto newnow = std::chrono::system_clock::now();
                                 endwait=now+newwait;
                                 if(newnow<endwait) {
                                    LOGGERICEWIRE("wait longer waittime=%u waited=%u\n",std::chrono::duration_cast<std::chrono::milliseconds>(newwait).count(), std::chrono::duration_cast<std::chrono::milliseconds>(newnow-now).count());
                                    sendCond.wait_until(lck,endwait, [this]{
                                               return shutdown|| sentAck;
                                               });
                                    }
                                  if(sentAck) {
                                        break;
                                        }
                                 }
                              
                              if(!sentAck&&notack) {
                                    auto waittime= std::chrono::microseconds(RTO*timesRTO*100);
                                    now = std::chrono::system_clock::now();
                                    endwait= now + waittime;
                                    continue;
                                    }
                               else {
                                   break;
                                    }
                                }
                         else {
                               endwait=now+waittime;
                               continue;
                               }
                         }
                  //firstround=false;
                 }
              }
        rel_msec=sendpacket(agent, trans_id,data,len, totalminuslastunits, starttime2);
        auto now = std::chrono::system_clock::now();
        auto waittime= std::chrono::microseconds(RTO*timesRTO*100);
        auto endwait= now + waittime;
        while(true) {
            std::unique_lock<std::mutex> lck( sendMutex);
            sendCond.wait_until(lck,endwait, [this]{
                   return shutdown|| lastAcked;
                   });
           if(shutdown) {
                    LOGGERICE("%d senddata: shutdown 5\n",side);
                    return -1;
                    }
            if(lastAcked) {
                    break;
                    }
              else {
                auto newnow = std::chrono::system_clock::now();
                if(newnow>=endwait) {
                       LOGGERICEWIRE("trans_id=%d RTO=%d waittime=%d final took too long\n",trans_id,RTO,waittime);
                       if((newnow-now)> std::chrono::microseconds(RTO*timesRTO*100*16)) {
                            LOGGERICE("%d senddata endConnection c\n",side);
                            lck.unlock();
                            con->endConnection();
                            return -1;
                            }
                        if(!acknowledged[totalminuslastunits]) {
                                ++retries;
                                LOGGERICEWIRE("trans_id=%d side=%d senddata final packet %d not acknowledged\n",trans_id,side,totalminuslastunits);
                                lck.unlock();
                                rel_msec= sendpacket(agent, trans_id,data,len, totalminuslastunits, starttime2);
                                lck.lock();
                                if(shutdown) {
                                    LOGGERICE("%d senddata: shutdown 6\n",side);
                                    return -1;
                                    }
                                now=newnow;
                                endwait= newnow + waittime;
                                continue;
                                }
                          else {
                                break;
                            }
                        }
                     else {
                            continue;
                            }
                     }
                  }
        if(shutdown) {
            LOGGERICE("%d senddata: shutdown 5\n",side);
            return -1;
            }
        // Keep a short record of bulk transfers or retries, not every ACK.
        if (len >= 16*1024 || retries)
            LOGGERICE("transfer complete host=%d side=%d bytes=%d packets=%d retries=%u\n",
                      allindex,side,len,totalminuslastunits+1,retries);
        return len;

        }

void ICE_data::setshutdown() {
    shutdown=true;
    {
    std::lock_guard<std::mutex> lck(doSendMutex);
    doSend=true;
    doSendCond.notify_one();                        
    }
    LOGGERICE("allindex=%d side=%d setshutdown() doSend(%p).release()\n",allindex,side,&doSend);
    receiveCond.notify_all();
    sendCond.notify_all();
    }

void ICE_data::sendshutDown(juice_agent_t *agent) {
       ICEConnect *con=owner;
       if(!con) {
          LOGGERICE( "ICE_data::end connections[%d]==null\n",allindex);
          return;
          }
       if(!con->isConnected)  {
          LOGGERICE( "ICE_data::end side=%d allindex=%d !isConnected\n",side,allindex);
          return;
          }
       if(!agent) {
          LOGGERICE( "ICE_data::end side=%d allindex=%d agent==null\n",side,allindex);
          return;
          }
       LOGGERICE("sendshutDown(%p) allindex=%d\n",agent,allindex);
       for(int i=0;!sendShutdown&&i<5;++i) {
            uint32_t rel_msec=getRelMsec(starttime);
            udp_header  head{.rel_msec=rel_msec,.com=SHUTDOWN,.side=side,.ack=false,.trans_id=send_trans_id};
            if(!sendWithError(agent, reinterpret_cast<const char *>(&head),sizeof(udp_header))) {
                return;
                }
            usleep(RTO*100*(i+1));
            }
       LOGGERICE("end sendshutDown(%p) allindex=%d sendShutDown=%d\n",agent,allindex,sendShutdown);
    }
void ICE_data::shutDown(juice_agent_t *agent) {
          setshutdown();
          if(!sendShutdown) {
               LOGGERICE("shutDown send_trans_id=%d side=%d\n",send_trans_id,side);
               sendshutDown(agent);
               }
           else
               LOGGERICE("shutDown send_trans_id=%d side=%d already done\n",send_trans_id,side);
            }
void ICE_data::end(juice_agent_t *agent) {
       setshutdown();
       LOGGERICE("ICE_data::end allindex=%d send_trans_id=%d side=%d\n",allindex,send_trans_id,side);
       ICEConnect *con=owner;
       if(!con) {
          LOGGERICE( "ICE_data::end connections[%d]==null\n",allindex);
          return;
          }
       if(!con->isConnected)  {
          LOGGERICE( "ICE_data::end side=%d allindex=%d !isConnected\n",side,allindex);
          return;
          }
       if(!agent) {
          LOGGERICE( "ICE_data::end side=%d allindex=%d agent==null\n",side,allindex);
          return;
          }
       for(int i=0;!sendStop&&i<5;++i) {
            uint32_t rel_msec=getRelMsec(starttime);
            udp_header  head{.rel_msec=rel_msec,.com=END,.side=side,.ack=false,.trans_id=send_trans_id};
            if(!sendWithError(agent, reinterpret_cast<const char *>(&head),sizeof(udp_header)))
                    return;
            usleep(RTO*100*(i+1));
            }
         LOGGERICE("end ICE_data::end  side=%d\n",side);
        }

int ICE_data::receive(juice_agent_t *agent,char *buf, const int maxbuf,int timeoutSecs) {
        if(shutdown) {
           LOGGERICE("ICE_data::receive side=%d, but shutdown\n",side);
           resetReceive();
          if(!sendShutdown) 
               sendshutDown(agent);
           return -1;
           }
        if(!agent) {
           LOGGERICE("ICE_data::receive side=%d, but agent=null\n",side);
           resetReceive();
           return -1;
           }
        intmax_t waittime=RTO*100*timesRTO;
        int asked=0;
        uint32_t beginReceive=time(nullptr);
        // Steady, so a wall-clock correction cannot stretch or cut the timeout.
        const auto deadline=std::chrono::steady_clock::now()+std::chrono::seconds(timeoutSecs);
        while(true) {
            if(timeoutSecs>0) {
                const intmax_t left=std::chrono::duration_cast<std::chrono::microseconds>(
                        deadline-std::chrono::steady_clock::now()).count();
                if(left<=0) {
                    LOGGER("receive: allindex=%d side=%d nothing within %d s\n",allindex,side,timeoutSecs);
                    return -1;
                    }
                waittime=std::min<intmax_t>(waittime,left);
                }
            LOGGERICEWIRE("side=%d ICE_data::receive before wait_for %d microsecs\n",side,waittime);
            {
            std::unique_lock<std::mutex> lck(receiveMutex);
            receiveCond.wait_for(lck,std::chrono::microseconds(waittime), [this,agent,&waittime,&asked,beginReceive,&lck]{
                if(shutdown) {
                    LOGGERICE("allindex=%d side=%d receive: wait_for shutdown\n",allindex,side);
                    return true;
                    }
                if(datalen>offset)
                    return true;
                if(!askedData) {
                    ICEConnect *con=owner;
                    if(con->isConnected)  {
                           if(asked>10) {
                                if((time(nullptr)-beginReceive)>3*60) {
                                    LOGGERICE("allindex=%d receive: askedData 11 times\n", allindex);
                                    lck.unlock();
                                    con->endConnection();
                                    lck.lock();
                                    return true;
                                    }
                                }
                           lck.unlock();
                           askdata(agent);
                           lck.lock();
                           ++asked;
                           waittime=RTO*100*asked*2;
                           if(shutdown) {
                                LOGGERICE("%d receive: askdata shutdown\n",side);
                                return true;
                                }
                           }
                    else {
                        LOGGERICEWIRE("receive: allindex=%d side=%d receive:~isConnected\n",allindex,side);
                        waittime=5*60*1000*1000;
                        }
                    }
                 else {
                      LOGGERICEWIRE("receive: allindex=%d side=%d askedData\n",allindex,side);
                      waittime=5*60*1000*1000;
                      }
                 return datalen>offset;
                 });
                 }
               if(shutdown) {
                    return -1;
                    }

               if(datalen>offset)
                  break;
              };
        if(shutdown) {
                LOGGERICE("%d receive: return shutdown\n",side);
               if(!sendShutdown) 
                       sendshutDown(agent);
                return -1;
                }
        int left=databuf.size()-offset;
        int use=std::min(left,maxbuf);
        memcpy(buf,&databuf[offset],use);
        LOGGERICEWIRE("receivedata offset=%d len=%d\n",offset,use);
        offset+=use;
        if(offset==datalen) {
            resetReceive();
            }
        return use;
        }
