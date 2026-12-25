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
/*      Fri Nov 21 11:12:24 CET 2025                                                 */
#pragma once

#include <stdint.h>
#include <vector>
#include <atomic>
#include <mutex>
#include <string_view>
#include "passhost.hpp"
#include "crypt.h"
#include "backup.hpp"
#include "CloneCheckpointDelivery.hpp"
template<int nr> using unique_al= std::unique_ptr<uint8_t[],ardeleter<nr,uint8_t>> ;
inline constexpr int clone_transport_unknown = 0;
inline constexpr int clone_transport_local_ice = 1;
inline constexpr int clone_transport_turn = 2;

class Connect {
    CloneCheckpointDelivery cloneCheckpoints;
    // The file acknowledgement is not proof of durable application by the
    // peer. Re-offer a stable profile periodically while this session stays up.
    CloneAcknowledgedDelivery<64, 16 * 1024, 15 * 60> cloneCalibrationProfiles;
    CloneSessionCooldown<256> cloneCalibrationPulls;
    CloneAcknowledgedDelivery<1, static_cast<size_t>(INT32_MAX)> cloneJournalSnapshot;
protected:
public:
    std::atomic_flag senduprunning{};
    int allindex;
    std::atomic_bool finish{false};
    bool receiving=false;
    std::atomic_bool receiverCommandsEnabled{true};
    std::mutex receiverCommandsMutex;
    Connect(int index):allindex(index) {}
    void setReceiverCommandsEnabled(bool enabled) {
        receiverCommandsEnabled.store(enabled, std::memory_order_release);
        if (!enabled)
            resetCloneDeliveryCaches();
    }
    void waitForReceiverCommandsIdle() {
        std::lock_guard<std::mutex> lock(receiverCommandsMutex);
    }

virtual bool isICE() const { return false; }
virtual int setindex(int index) {
        allindex=index; 
        return 1;
        }
    bool testreceivemagic(passhost_t *pass);
    bool sendcrypt(crypt_t *ctx,uint8_t *data,int datalen);
    bool openfile(crypt_t *ctx,const char *name);
    std::pair<int,int> interpret(passhost_t *host,crypt_t *ctx,senddata_t *datain,int len);
    int interpretcommands(passhost_t *host,crypt_t *ctx,senddata_t *com,int totlen);
    bool getcom( passhost_t *host,ascon_aead_ctx_t *ctx);
//    unique_al<4> receivedatanopass(const int totlen);
//    dataonlyptr receivedataonly(crypt_t *ctx,const int len);
    dataonlyptr receivedataonly_s(crypt_t *ctx,const int len);
    unique_al<4>  receivedatapass(crypt_t *ctx,int messlen);
//    unique_al<4> receivedata( crypt_t *ctx,const int len);
    bool    receivepassinit(passhost_t *host,ascon_aead_ctx_t *ctx);
    bool    getcommandspassinit(passhost_t *host);
    bool    getcommands(passhost_t *host);
    bool    activegetcommands(passhost_t *host,crypt_t *ctx);
    bool receivecrypt(crypt_t *ctx,uint8_t *uit);
    int16_t sendopen(crypt_t *pass,std::string_view name);
    bool getack();
    bool sendcommand(const unsigned char *buf,int buflen);
    bool sendfile(crypt_t *pass,const char *filename,uint32_t off,uint32_t len);
    bool sendScanCheckpoint(crypt_t *pass, std::string_view statePath, std::string_view bytes,
                            std::string_view pointerPath, std::string_view stateName);
    void resetCloneDeliveryCaches() {
        cloneCheckpoints.reset();
        cloneCalibrationProfiles.reset();
        cloneCalibrationPulls.reset();
        cloneJournalSnapshot.reset();
    }
    bool sendcommandpass(ascon_aead_ctx_t *ctx,const unsigned char *buf,int buflen,bool askack);
    bool sendcommand(crypt_t *pass,const unsigned char *buf,int buflen);
//    bool noacksendcommand(crypt_t *pass,const unsigned char *buf,int buflen);
    bool sendone(crypt_t *pass, const uint32_t com);
    bool noacksendone(crypt_t *pass, const uint32_t com);
    bool sendbackupstop(crypt_t *pass);
    bool sendResetDevices(crypt_t *pass);
    bool sendbackup(crypt_t *pass);
    bool sendwakeupstream(crypt_t *pass);
    bool sendrender(crypt_t *pass);
    bool    senduint16(crypt_t*pass,uint16_t com,uint16_t arg);
    bool sendStartSendCalibrate(crypt_t *pass,const uint16_t sensorindex);
    int pushMirrorCalibrationProfile(crypt_t *pass, std::string_view path,
                                     std::string_view json);
    int pushCloneJournalSnapshot(crypt_t *pass, std::string_view json);
    int pullMirrorCalibrationProfile(crypt_t *pass, std::string_view serial,
                                     bool activeSensor = true);
    bool sendBlueWatch(crypt_t *pass,int8_t stream,int8_t nums);
    bool sendshowglucose(crypt_t *pass,const uint16_t sensorindex);
    bool sendrender(crypt_t *pass,const uint16_t type);
   // bool newsenddata(crypt_t *pass,const std::vector<subdata>&data,const std::string_view naar,uint16_t dowith,const uint8_t *extra,int extralen);
   // bool newsenddata(crypt_t *pass,const int offset,const senddata_t *data,const int datalen,const string_view naar,uint16_t dowith,const uint8_t *extra,int extralen);

 bool senddata(crypt_t *pass,const std::vector<subdata>&data,const std::string_view naar,uint16_t dowith=0,const uint8_t *extra=nullptr, int extralen=0) ;
    bool senddata(crypt_t *pass,const int offset,const senddata_t *data,const int datalen,const std::string_view naar,uint16_t dowith=0,const uint8_t *extra=nullptr,int extralen=0) ;
    void   sendpassinit(passhost_t *host,crypt_t *ctx);
    int testsendmagic(passhost_t *pass);
    int shakehands(passhost_t *pass,char stype);
    int makeconnection(passhost_t *pass,crypt_t*ctx,char stype);
   bool    getcommandsnopass(passhost_t *host) ;
bool sendtype(char type);
bool receiveConnect(passhost_t *hostptr);

 virtual int makeconnection2(passhost_t *pass,char stype)=0;
 virtual ssize_t  r_sendni(const void *buf, size_t len)=0; 
 virtual ssize_t  r_recvni(void *buf, size_t len)=0;
 virtual ssize_t  s_sendni(const void *buf, size_t len)=0; 
 virtual ssize_t  s_recvni(void *buf, size_t len)=0;
 virtual void shutdownReceiver()=0;
 virtual void shutdownSender()=0;
 virtual void restartReceiver()=0;
 virtual void restartSender()=0;

 virtual    void  closeReceiverConnection() =0;
 virtual    void  closeSenderConnection() =0;
 virtual  int  getSenderIdent() const =0;
 virtual  int  getReceiverIdent() const =0;
 virtual uint64_t senderConnectionGeneration() const {
        return static_cast<uint32_t>(getSenderIdent());
        }
 virtual  bool  isConnectedReceiver() const =0;
 virtual  bool  isConnectedSender() const =0;
virtual void setSenderTimeouts()  =0;
virtual void setReceiverTimeouts()  =0;
virtual void endConnection()  =0;
virtual int cloneTransportCode() const { return clone_transport_unknown; }

template <typename T> bool senddata(crypt_t *pass,const int offset,const T *startin,const T* endin,const std::string_view naar,uint16_t dowith=0,const uint8_t *extra=nullptr, int extralen=0) {
	const senddata_t *start=reinterpret_cast<const senddata_t*>(startin);	
	const senddata_t *end=reinterpret_cast<const senddata_t*>(endin);	
	int len=end-start;
	return senddata(pass,offset*sizeof(T),start,len,naar,dowith);
	}


typedef	bool (Connect::*noacksendcommand_type)(const unsigned char *,int );
template <noacksendcommand_type noacksendcommand>
bool gensendcommandpass(ascon_aead_ctx_t *ctx,const unsigned char *buf,int buflen,bool (Connect::*getack)()) ;
bool s_sendcommandpass(ascon_aead_ctx_t *ctx,const unsigned char *buf,int buflen,bool askack);
bool s_noacksendcommand(crypt_t *pass,const unsigned char *buf,int buflen) ;
bool s_noacksendcommandonly(const unsigned char *buf,int buflen);
bool r_noacksendcommand(crypt_t *pass,const unsigned char *buf,int buflen);
typedef ssize_t  (Connect::*recvni_type)(void *, size_t );
typedef ssize_t  (Connect::*sendni_type)(const void *, size_t );
typedef int (Connect::*getIdent_type)() const;
template<sendni_type sendni,getIdent_type getIdent>
bool noacksendcommand(const unsigned char *buf,int buflen) ;
template<recvni_type recvni,getIdent_type getIdent> unique_al<4>  receivedatapass_alg(crypt_t *ctx,int messlen) ;
unique_al<4>  receivedatapass_r(crypt_t *ctx,int messlen) {
    return receivedatapass_alg<&Connect::r_recvni,&Connect::getReceiverIdent>(ctx, messlen) ;
    }
unique_al<4>  receivedatapass_s(crypt_t *ctx,int messlen) {
    return receivedatapass_alg<&Connect::s_recvni,&Connect::getSenderIdent>(ctx, messlen) ;
    }

unique_al<4> receivedata_r( crypt_t *ctx,const int len) {
    if(ctx==nullptr) 
        return receivedatanopass_r(len);
    else return receivedatapass_r( ctx, len) ;
    }
unique_al<4> receivedata_s( crypt_t *ctx,const int len) {
    if(ctx==nullptr) 
        return receivedatanopass_s(len);
    else return receivedatapass_s( ctx, len) ;
    }

template<recvni_type recvni,getIdent_type getIdent> unique_al<4> receivedatanopassalg(const int totlen);

 unique_al<4> receivedatanopass_r(const int totlen) {
    return receivedatanopassalg<&Connect::r_recvni,&Connect::getReceiverIdent>( totlen);
    }
 unique_al<4> receivedatanopass_s(const int totlen) {
    return receivedatanopassalg<&Connect::s_recvni,&Connect::getSenderIdent>( totlen);
    }

virtual ~Connect() = default;
};
