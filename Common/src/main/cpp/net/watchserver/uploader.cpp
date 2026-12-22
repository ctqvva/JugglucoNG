#if 1
//#ifndef WEAROS
#include <jni.h>
#include <algorithm>
#include <atomic>
#include <cctype>
#include <climits>
#include <cmath>
#include <ctime>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>
#include "settings/settings.hpp"
#include "fromjava.h"
#include "share/logs.hpp"
#include "sensoren.hpp"
#include "nums/numdata.hpp"
#include "common.hpp"
#include "nightscoutbacklog.hpp"
extern Settings *settings;
extern Sensoren *sensors;
constexpr int HTTP_OK=200;
constexpr int HTTP_CREATED=201;
constexpr int HTTP_CONFLICT=409;
/*[
  {
    "type": "string",
    "dateString": "string",
    "date": 0,
    "sgv": 0,
    "direction": "string",
    "noise": 0,
    "filtered": 0,
    "unfiltered": 0,
    "rssi": 0
  }
]

[{"device":"xDrip-LibreReceiver","date":1678294924000,"dateString":"2023-03-08T18:02:04.000+0100","sgv":63,"delta":-1.993,"direction":"Flat","type":"sgv","filtered":63000,"unfiltered":63000,"rssi":100,"noise":1}]1
*/
extern JNIEnv *getenv();
extern jclass JNINightscoutCalibration;

jclass nightpostclass=nullptr;
jstring jnightuploadEntriesurl=nullptr;
jstring jnightuploadEntries3url=nullptr;
jstring jnightuploadTreatmentsurl=nullptr;
jstring jnightuploadTreatments3url=nullptr;
jstring jnightuploadDevicestatusurl=nullptr;
jstring jnightuploadDevicestatus3url=nullptr;
jstring jnightuploadsecret= nullptr;
jclass nightscoutcalibrationclass=nullptr;
static int lastNightUploadCode = 0;
static std::atomic<int> lastNightUploadResponseCode{0};
static std::atomic<long long> lastNightUploadAttemptTime{0};
static std::atomic<long long> lastNightUploadSuccessTime{0};
static std::atomic<int> lastNightUploadWaitMinutes{0};
static std::atomic<time_t> lastSensorStartAttempt{0};
static bool lastNightUploadConfigError = false;
static constexpr int maxRecentNightUploadSensors = 1024;
static nightscout_backlog::RecentUploads<maxRecentNightUploadSensors> recentNightUploads;
static nightscout_backlog::ResetRequest uploaderReset;
/*
void makeuploadurl(JNIEnv *env) {
        const int namelen=settings->data()->nightuploadnamelen;
        const char *name=settings->data()->nightuploadname;
        static constexpr const char lasturl[]=R"(/api/v1/entries)";
        char fullname[namelen+sizeof(lasturl)];
        memcpy(fullname,name,namelen);
        memcpy(fullname+namelen,lasturl,sizeof(lasturl));
        if(jnightuploadEntriesurl)
            env->DeleteGlobalRef(jnightuploadEntriesurl);
        auto local=env->NewStringUTF(fullname);
        jnightuploadEntriesurl=  (jstring)env->NewGlobalRef(local);
        env->DeleteLocalRef(local);
        } */
static bool hasScheme(std::string_view text) {
    return text.rfind("http://", 0) == 0 || text.rfind("https://", 0) == 0;
    }

static int normalizeNightscoutBaseUrl(char *dest, int destsize, const char *src, int srclen) {
    if(!dest || destsize <= 0) {
        return 0;
        }
    if(!src || srclen <= 0) {
        dest[0]='\0';
        return 0;
        }
    const char *start=src;
    const char *end=src+srclen;
    while(start<end && isspace(static_cast<unsigned char>(*start)))
        ++start;
    while(end>start && isspace(static_cast<unsigned char>(end[-1])))
        --end;
    std::string normalized(start,end-start);
    if(normalized.empty()) {
        dest[0]='\0';
        return 0;
        }
    if(!hasScheme(normalized)) {
        normalized.insert(0,"https://");
        }
    while(!normalized.empty() && normalized.back()=='/')
        normalized.pop_back();
    const auto entriespos=normalized.find("/api/");
    if(entriespos!=std::string_view::npos)
        normalized.resize(entriespos);
    int len=std::min<int>(normalized.size(),destsize-1);
    memcpy(dest,normalized.data(),len);
    dest[len]='\0';
    return len;
    }

static bool makeuploadurl(JNIEnv *env,std::string_view pathstr,jstring &url) {

        const int namelen=settings->data()->nightuploadnamelen;
        const char *name=settings->data()->nightuploadname;
        if(namelen<=0 || !hasScheme(std::string_view(name,namelen))) {
            if(url) {
                env->DeleteGlobalRef(url);
                url=nullptr;
                }
            return false;
            }
        char fullname[namelen+pathstr.size()+1];
        memcpy(fullname,name,namelen);
        memcpy(fullname+namelen,pathstr.data(),pathstr.size()+1);
        auto local=env->NewStringUTF(fullname);

        if(url)
            env->DeleteGlobalRef(url);
        url=  (jstring)env->NewGlobalRef(local);
        env->DeleteLocalRef(local);
        return true;
        }
static bool makeuploadurls(JNIEnv *env) {
    const bool entriesv1=makeuploadurl(env,R"(/api/v1/entries)",jnightuploadEntriesurl);
    const bool entriesv3=makeuploadurl(env,R"(/api/v3/entries)",jnightuploadEntries3url);
    const bool treatmentsv1=makeuploadurl(env,R"(/api/v1/treatments)",jnightuploadTreatmentsurl);
    const bool treatmentsv3=makeuploadurl(env,R"(/api/v3/treatments)",jnightuploadTreatments3url);
    //devicestatus carries the uploader battery and the journal IOB. A failure here must not hold
    //back glucose, so both forms are built but deliberately left out of the readiness check: they
    //can only fail on the same base URL that entries and treatments already gate on.
    makeuploadurl(env,R"(/api/v1/devicestatus)",jnightuploadDevicestatusurl);
    makeuploadurl(env,R"(/api/v3/devicestatus)",jnightuploadDevicestatus3url);
    return entriesv1&&entriesv3&&treatmentsv1&&treatmentsv3;
    }

static bool ensureNightscoutBaseUrl() {
    char normalized[sizeof(settings->data()->nightuploadname)]{};
    const int len=normalizeNightscoutBaseUrl(
        normalized,
        sizeof(normalized),
        settings->data()->nightuploadname,
        settings->data()->nightuploadnamelen
    );
    if(len<=0)
        return false;
    if(len!=settings->data()->nightuploadnamelen || memcmp(normalized,settings->data()->nightuploadname,len)!=0) {
        memcpy(settings->data()->nightuploadname,normalized,len+1);
        settings->data()->nightuploadnamelen=len;
        settings->updated();
        }
    return true;
    }

#include "datestring.hpp"
static void makeuploadsecret(JNIEnv *env) {
        const bool useV3=settings->data()->nightscoutV3;
        if(useV3) {
            jnightuploadsecret=nullptr;
            }
        else  {
            if(jnightuploadsecret)
                env->DeleteGlobalRef(jnightuploadsecret);

            const char *secret=settings->data()->nightuploadsecret;
            std::string encoded=sha1encode(secret,strlen(secret));
            auto local=env->NewStringUTF(encoded.data());
            jnightuploadsecret=  (jstring)env->NewGlobalRef(local);
            }
        }
//Live managed readings wake the uploader from their own BLE driver threads, while the settings
//screen and MainActivity wake it from the UI thread. Both reach inituploader() whenever the
//uploader thread is not running yet, and makeuploadsecret()/makeuploadurl() replace shared
//global refs with DeleteGlobalRef+NewGlobalRef. Serialize the whole init so no caller can be
//left holding a freed global ref.
static std::mutex inituploadermutex;

bool inituploader(JNIEnv *env) {
    std::lock_guard<std::mutex> initlock(inituploadermutex);
    if(!settings->data()->nightuploadon)
        return false;
    if(!ensureNightscoutBaseUrl()) {
        lastNightUploadCode = -2;
        lastNightUploadResponseCode = -2;
        lastNightUploadConfigError = true;
        return false;
        }
    if(nightpostclass==nullptr) {
        constexpr const char nightpostclassstr[]="tk/glucodata/NightPost";
        if(jclass cl=env->FindClass(nightpostclassstr)) {
            LOGGER("found %s\n",nightpostclassstr);
            nightpostclass=(jclass)env->NewGlobalRef(cl);
               env->DeleteLocalRef(cl);
               }
            else  {
            LOGGER("FindClass(%s) failed\n",nightpostclassstr);
            return false;
            }
        }
    if(nightscoutcalibrationclass==nullptr && JNINightscoutCalibration!=nullptr) {
        nightscoutcalibrationclass=JNINightscoutCalibration;
        }
    if(nightscoutcalibrationclass==nullptr) {
        constexpr const char calibrationclassstr[]="tk/glucodata/NightscoutCalibration";
        if(jclass cl=env->FindClass(calibrationclassstr)) {
            nightscoutcalibrationclass=(jclass)env->NewGlobalRef(cl);
            env->DeleteLocalRef(cl);
            }
        else if(env->ExceptionCheck()) {
            env->ExceptionClear();
            }
        }
    makeuploadsecret(env); 
    if(!makeuploadurls(env)) {
        lastNightUploadCode = -2;
        lastNightUploadResponseCode = -2;
        lastNightUploadConfigError = true;
        LOGSTRING("Nightscout uploader disabled until URL is valid\n");
        return false;
        }
    extern bool startuploaderthread();
    if(!startuploaderthread())
        return false;
    LOGAR("end inituploader");
    return true;
       }

static int getNightscoutCalibrationOverrideForItem(SensorGlucoseData *sens,const char *sensorname,int autoMgdl,int rawCurrent,long long timestampMillis,bool primaryIsResolved) {
    if(primaryIsResolved)
        return autoMgdl;
    // inituploader runs on the primary-uploader host only, so the class member it
    // fills is unset on a standalone watch; the load-time global always exists.
    jclass calibrationclass=nightscoutcalibrationclass;
    if(calibrationclass==nullptr)
        calibrationclass=JNINightscoutCalibration;
    if(calibrationclass==nullptr)  {
        LOGAR("calibration override: NightscoutCalibration class not loaded");
        return 0;
        }
    auto env=getenv();
    if(env==nullptr)  {
        LOGAR("calibration override: no JNI env");
        return 0;
        }
    const static jmethodID nightscoutCalibrationOverride = env->GetStaticMethodID(
        calibrationclass,
        "getNightscoutCalibrationOverride",
        "(Ljava/lang/String;IIIJ)I"
    );
    if(nightscoutCalibrationOverride==nullptr) {
        if(env->ExceptionCheck())
            env->ExceptionClear();
        return 0;
        }
    const std::string sensorId(sens->sensid());
    auto jsensor=env->NewStringUTF(sensorId.c_str());
    const auto *info=sens->getinfo();
    const int viewMode=info?info->viewMode:0;
    const int overrideValue=env->CallStaticIntMethod(
        calibrationclass,
        nightscoutCalibrationOverride,
        jsensor,
        viewMode,
        autoMgdl,
        rawCurrent,
        timestampMillis
    );
    env->DeleteLocalRef(jsensor);
    if(env->ExceptionCheck()) {
        env->ExceptionClear();
        return 0;
        }
    return overrideValue;
    }

static bool isNightUploadSuccess(const int res) {
    return res==HTTP_OK || res==HTTP_CREATED;
    }

static bool isNightUploadAccepted(const int res) {
    return isNightUploadSuccess(res) || res==HTTP_CONFLICT;
    }

//`before` is the time of the reading just ahead of `tim` on that sensor, 0 when not known.
static void rememberRecentNightUpload(const int sensorid,const uint32_t tim,const uint32_t before) {
    recentNightUploads.remember(sensorid,tim,before);
    }

static void pruneRecentNightUpload(const int sensorid,const uint32_t tim) {
    recentNightUploads.prune(sensorid,tim);
    }

static bool isRecentNightUploadCovered(const int sensorid,const uint32_t tim) {
    return recentNightUploads.covered(sensorid,tim);
    }

//"Fewer readings" for sent readings: seconds between readings sent to Nightscout, 0 for every
//reading. Every other exchange output is thinned in Java (ExchangeOutputPolicy); without this the
//uploader posted every reading of a 1-minute sensor. Uploader thread only, refreshed once per pass.
static int uploadIntervalSeconds=0;

//Whether "Fewer readings" holds the reading at pos back. The rule ExchangeUpdateGate applies to the
//other outputs: the first reading of each interval, counted on the reading's own time, is sent and
//the rest of that interval is not. It depends on the stored readings only, so the live upload, a
//history pass, a resend and a conflict retry all pick the same readings.
//Read-only: never calls ScanData::valid(), which patches a zero timestamp.
static bool isThinnedOutUpload(std::span<const ScanData> gdata,const int pos) {
    if(uploadIntervalSeconds<=0||pos<=0||pos>=(int)gdata.size())
        return false;
    const uint32_t tim=gdata[pos].gettime();
    if(!tim)
        return false;
    const uint32_t intervalStart=tim-tim%(uint32_t)uploadIntervalSeconds;
    constexpr int lookback=64;
    for(int i=pos-1;i>=0&&i>=pos-lookback;--i) {
        const ScanData &el=gdata[i];
        const uint32_t eltime=el.gettime();
        if(!eltime)
            continue;
        if(eltime<intervalStart)
            return false;
        if(const int g=el.getmgdL();g>0&&g<552)
            return true;
        }
    return false;
    }

//The reading ahead of position `iter`, as far back as a few invalid ones allow. A reading sent
//ahead of the cursor only extends the range kept for the sensor when it directly follows the
//range's end, so a guess here would claim a reading was sent that never was. A reading "Fewer
//readings" held back is returned as well: it was not sent, so the range must not span it, or it
//would count as sent once the setting is turned off.
static uint32_t previousUploadTime(std::span<const ScanData> gdata,const int iter,const uint32_t mintime) {
    constexpr int lookback=64;
    for(int pos=iter-1;pos>=0&&pos>=iter-lookback;--pos) {
        const ScanData &el=gdata[pos];
        if(el.valid(pos)&&el.gettime()>mintime)
            return el.gettime();
        }
    return 0;
    }

static uint16_t loadNightiter(const SensorGlucoseData *sens) {
    const auto *info=sens?sens->getinfo():nullptr;
    return info?__atomic_load_n(&info->nightiter,__ATOMIC_RELAXED):0;
    }

static NightscoutHistoryProgress::Batch beginNightHistory(SensorGlucoseData *sens,const int sensorid) {
    const auto batch=[&] {
        std::lock_guard lock(SensorGlucoseData::pollWriteMutex());
        return sens->nightscoutHistoryProgress.begin(sens->getinfo()->nightiter);
        }();
    if(batch.clearRecent)
        recentNightUploads.clear(sensorid);
    return batch;
    }

static bool nightHistoryChanged(const SensorGlucoseData *sens,const NightscoutHistoryProgress::Batch &batch) {
    std::lock_guard lock(SensorGlucoseData::pollWriteMutex());
    return sens->nightscoutHistoryProgress.changed(batch);
    }

static void advanceNightiter(SensorGlucoseData *sens,const NightscoutHistoryProgress::Batch &batch,const int target) {
    const auto bounded=static_cast<uint16_t>(
        std::clamp(target,0,static_cast<int>(std::numeric_limits<uint16_t>::max())));
    std::lock_guard lock(SensorGlucoseData::pollWriteMutex());
    sens->nightscoutHistoryProgress.acknowledge(batch,bounded,sens->getinfo()->nightiter);
    }


//static boolean upload(String httpurl,byte[] postdata,String secret) ;
extern vector<Numdata*> numdatas;
static void reset() {
    const int last=sensors->last();
    settings->data()->nightsensor=0;
    settings->data()->lastuploadtime=0;
    recentNightUploads.clear();
    lastSensorStartAttempt=0;
    for(int sensorid=0;sensorid<=last;sensorid++) {
        if(SensorGlucoseData *sens=sensors->getSensorData(sensorid)) {
            __atomic_store_n(&sens->getinfo()->nightiter,0,__ATOMIC_RELAXED);
            }
        }
    for(auto *numdata:numdatas)
        numdata->setNightSend(0);
    }
static int nightupload(jstring jnightuploadurl,const char *data,int len,bool put) {
    if(jnightuploadurl==nullptr) {
        lastNightUploadCode = -2;
        lastNightUploadResponseCode = -2;
        lastNightUploadConfigError = true;
        return -2;
        }
    const static jmethodID upload=getenv()->GetStaticMethodID(
        nightpostclass,"uploadNative","(Ljava/lang/String;[BLjava/lang/String;Z)I");
    auto env=getenv();
    jbyteArray uit=env->NewByteArray(len);
        env->SetByteArrayRegion(uit, 0, len,(const jbyte *)data);
    lastNightUploadAttemptTime = static_cast<long long>(time(nullptr));
    int res=env->CallStaticIntMethod(nightpostclass,upload,jnightuploadurl,uit,jnightuploadsecret,put);
    lastNightUploadCode = res;
    lastNightUploadResponseCode = res;
    lastNightUploadConfigError = (res==-2);
    if(res==HTTP_OK || res==201) {
        lastNightUploadSuccessTime = static_cast<long long>(time(nullptr));
        lastNightUploadConfigError = false;
    }
    LOGGER("nightupload=%d\n",res);
    env->DeleteLocalRef(uit);
    return res;
    }
int nightuploadEntries(const char *data,int len) {
    return nightupload(jnightuploadEntriesurl,data,len,false);
    }
int nightuploadEntries3(const char *data,int len) {
    return nightupload(jnightuploadEntries3url,data,len,false);
    }

int nightuploadTreatments(const char *data,int len) {
    return nightupload(jnightuploadTreatmentsurl,data,len,true);
    }
int nightuploadTreatments3(const char *data,int len) {
    return nightupload(jnightuploadTreatments3url,data,len,false);
    }
//The endpoint follows the configured API version, like entries and treatments do. v1 and v3
//disagree on more than the path: v3 takes a single document rather than an array and rejects one
//without an "app" field, so the callers build the matching shape for devicestatusIsV3().
static bool devicestatusIsV3() {
    return settings->data()->nightscoutV3 && jnightuploadDevicestatus3url!=nullptr;
    }

static bool queueNightuploadAsync(jstring url,const char *data,int len,const bool sensorStart=false) {
    if(url==nullptr || nightpostclass==nullptr)
        return false;
    auto env=getenv();
    if(env==nullptr)
        return false;
    const static jmethodID uploadAsync=env->GetStaticMethodID(
        nightpostclass,
        "uploadDeviceStatusAsync",
        "(Ljava/lang/String;[BLjava/lang/String;Z)Z"
    );
    const static jmethodID sensorAsync=env->GetStaticMethodID(
        nightpostclass,
        "uploadSensorStartAsync",
        "(Ljava/lang/String;[BLjava/lang/String;Z)Z"
    );
    const auto method=sensorStart?sensorAsync:uploadAsync;
    if(method==nullptr) {
        if(env->ExceptionCheck())
            env->ExceptionClear();
        LOGSTRING("Nightscout device-status async method unavailable\n");
        return false;
        }
    jbyteArray payload=env->NewByteArray(len);
    if(payload==nullptr)
        return false;
    env->SetByteArrayRegion(payload,0,len,reinterpret_cast<const jbyte *>(data));
    if(env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(payload);
        return false;
        }
    const jboolean queued=env->CallStaticBooleanMethod(
        nightpostclass,
        method,
        url,
        payload,
        jnightuploadsecret,
        JNI_FALSE
    );
    env->DeleteLocalRef(payload);
    if(env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
        }
    return queued==JNI_TRUE;
    }

//Phone battery percentage via NightPost.batteryPercent(), or -1 when unavailable.
static int getUploaderBatteryPercent() {
    if(nightpostclass==nullptr)
        return -1;
    auto env=getenv();
    if(env==nullptr)
        return -1;
    const static jmethodID mid=env->GetStaticMethodID(nightpostclass,"batteryPercent","()I");
    if(mid==nullptr) {
        if(env->ExceptionCheck())
            env->ExceptionClear();
        return -1;
        }
    const jint res=env->CallStaticIntMethod(nightpostclass,mid);
    if(env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return -1;
        }
    return res;
    }

//Nightscout reads its uploader-battery pill from devicestatus[].uploader.battery. Matches the
//shape xDrip+ posts, so existing Nightscout installs pick it up with no configuration. Issue #113.
static time_t lastdevicestatusattempt=0;
//The uploader wakes on every new reading, which is once a minute for some sensors. Battery does
//not move that fast and a devicestatus attempt per minute would waste power when the endpoint is
//unsupported. Throttle attempts rather than only successes so failures remain best-effort.
static constexpr const int devicestatusintervalsecs=15*60;

static bool uploadDeviceStatus() {
    if(jnightuploadDevicestatusurl==nullptr)
        return true;
    const time_t nu=time(nullptr);
    if(lastdevicestatusattempt && (nu-lastdevicestatusattempt)<devicestatusintervalsecs)
        return true;
    lastdevicestatusattempt=nu;
    const int battery=getUploaderBatteryPercent();
    if(battery<0||battery>100)
        return true;
    char buf[256];
    char *ptr=buf;
    const bool v3=devicestatusIsV3();
    //Same battery document either way; only the wrapper differs. v3 takes the document on its
    //own and refuses one without "app" ("Bad or missing app field"), where v1 takes an array
    //and ignores the field.
    if(v3) {
        addar(ptr,R"({"app":"JugglucoNG","device":"JugglucoNG","date":)");
        addjsonint(ptr,(long long)nu*1000LL);
        addar(ptr,R"(,"utcOffset":0,"created_at":")");
        }
    else {
        addar(ptr,R"([{"device":"JugglucoNG","created_at":")");
        }
    addNightscoutDateStringGMT(ptr,time(nullptr));
    addar(ptr,R"(","uploader":{"battery":)");
    addjsonint(ptr,battery);
    //addar takes the literal by array reference, so the two shapes cannot share one call.
    if(v3)
        addar(ptr,R"(,"type":"PHONE"}})");
    else
        addar(ptr,R"(,"type":"PHONE"}}])");
    *ptr='\0';
    jstring url=v3?jnightuploadDevicestatus3url:jnightuploadDevicestatusurl;
    const bool queued=queueNightuploadAsync(url,buf,ptr-buf);
    LOGGER("Nightscout device-status battery=%d queued=%d\n",battery,queued);
    return queued;
    }

//Journal IOB/eIOB/COB devicestatus. Setting check, cadence and payload live on
//the Java side (NightPost/NightscoutIobDeviceStatus) where the journal is
//reachable and unit-testable; this just hands over the endpoint. Same
//best-effort contract as the battery devicestatus above: never blocks the
//serialized upload loop.
static void uploadIobDeviceStatus() {
    if(nightpostclass==nullptr || jnightuploadDevicestatusurl==nullptr)
        return;
    auto env=getenv();
    if(env==nullptr)
        return;
    const static jmethodID mid=env->GetStaticMethodID(
        nightpostclass,
        "maybeUploadIobDeviceStatus",
        "(Ljava/lang/String;Ljava/lang/String;)Z"
    );
    if(mid==nullptr) {
        if(env->ExceptionCheck())
            env->ExceptionClear();
        return;
        }
    env->CallStaticBooleanMethod(nightpostclass,mid,jnightuploadDevicestatusurl,jnightuploadsecret);
    if(env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        }
    }


static bool isNightscoutFollowerSensor(const SensorGlucoseData *sens);

//"Sensor Start" treatments so Nightscout's sage plugin shows the sensor age. One per sensor
//started in the last 30 days. It's fine to send this treatment repeatedly since Nightscout
//deduplicates it.
static int nextSensorStartIndex=-1;
static void uploadSensorStarts(const bool useV3) {
    jstring url=useV3?jnightuploadTreatments3url:jnightuploadTreatmentsurl;
    if(nightpostclass==nullptr || url==nullptr)
        return;
    const time_t nu=time(nullptr);
    const time_t lastAttempt=lastSensorStartAttempt.load();
    if(lastAttempt && nu>=lastAttempt && nu-lastAttempt<devicestatusintervalsecs)
        return;
    auto env=getenv();
    if(env==nullptr)
        return;
    const static jmethodID enabledmid=env->GetStaticMethodID(nightpostclass,"getUploadSensorStart","()Z");
    const static jmethodID labelmid=env->GetStaticMethodID(nightpostclass,"getSensorStartLabel","(Ljava/lang/String;)Ljava/lang/String;");
    const static jmethodID starttimemid=env->GetStaticMethodID(nightpostclass,"getSensorStartTime","(Ljava/lang/String;JI)J");
    if(enabledmid==nullptr || labelmid==nullptr || starttimemid==nullptr) {
        if(env->ExceptionCheck())
            env->ExceptionClear();
        return;
        }
    const jboolean enabled=env->CallStaticBooleanMethod(nightpostclass,enabledmid);
    if(env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
        }
    if(!enabled)
        return;
    const uint32_t oldest=nu-30*24*60*60;
    const int last=sensors->last();
    if(last<0) return;
    if(nextSensorStartIndex<0 || nextSensorStartIndex>last) nextSensorStartIndex=last;
    for(int checked=0,sensorid=nextSensorStartIndex;checked<=last;
        ++checked,sensorid=sensorid>0?sensorid-1:last) {
        const SensorGlucoseData *sens=sensors->getSensorData(sensorid);
        if(!sens || !sens->getinfo() || isNightscoutFollowerSensor(sens))
            continue;
        const auto *info=sens->getinfo();
        const unsigned family=info->managedFamilyCode();
        uint32_t start=sens->getstarttime();
        if(!start || start<oldest || start>nu+3600)
            continue;
        const std::string sensorId(sens->sensid());
        jstring startid=env->NewStringUTF(sensorId.c_str());
        if(!startid) return;
        const jlong resolved=env->CallStaticLongMethod(
            nightpostclass,starttimemid,startid,static_cast<jlong>(start),static_cast<jint>(family));
        env->DeleteLocalRef(startid);
        if(env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
            }
        if(resolved<=0)
            continue;
        start=static_cast<uint32_t>(resolved);
        if(start<oldest || start>nu+3600)
            continue;
        const std::string_view serial=sens->showsensorname();
        const std::string_view sid=sens->sensid();
        jstring jid=env->NewStringUTF(sensorId.c_str());
        if(!jid) return;
        auto jlabel=static_cast<jstring>(env->CallStaticObjectMethod(nightpostclass,labelmid,jid));
        env->DeleteLocalRef(jid);
        if(env->ExceptionCheck()) {
            env->ExceptionClear();
            return;
            }
        if(!jlabel) return;
        const char *labelChars=env->GetStringUTFChars(jlabel,nullptr);
        if(!labelChars) {
            env->DeleteLocalRef(jlabel);
            return;
            }
        const std::string label(labelChars);
        env->ReleaseStringUTFChars(jlabel,labelChars);
        env->DeleteLocalRef(jlabel);
        // JSON escaping can expand each input byte to six bytes.
        std::vector<char> buf(256+6*(label.size()+serial.size()+std::min(sid.size(),size_t{64})));
        char *ptr=buf.data();
        if(!useV3)
            *ptr++='[';
        addar(ptr,R"({"eventType":"Sensor Start","created_at":")");
        addNightscoutDateStringGMT(ptr,start);
        addar(ptr,R"(","date":)");
        addjsonint(ptr,(long long)start*1000LL);
        addar(ptr,R"(,"enteredBy":"JugglucoNG","app":"JugglucoNG","notes":")");
        addjsonescaped(ptr,label);
        *ptr++=' ';
        addjsonescaped(ptr,serial);
        addar(ptr,R"(","identifier":"sensorstart-)");
        addjsonescaped(ptr,sid.substr(0,64));
        addar(ptr,R"("})");
        if(!useV3)
            *ptr++=']';
        *ptr='\0';
        if(queueNightuploadAsync(url,buf.data(),ptr-buf.data(),true)) {
            lastSensorStartAttempt=nu;
            nextSensorStartIndex=sensorid>0?sensorid-1:last;
            }
        return;
        }
    }


extern double     calibrateONEtest(const SensorGlucoseData *sens,const ScanData &value);
extern double getdelta(float change);
extern std::string_view getdeltaname(float change);

//Every other exchange output gets data smoothing applied in Java, by
//CurrentDisplaySource.resolveCurrentForExchange. The Nightscout uploader builds its
//entries here, straight from the stored polls, so it has to run the same filter
//itself or Nightscout stays the one destination carrying unsmoothed values.
//Read/written by the uploader thread only, refreshed once per upload pass so a
//120-item backfill chunk does not cross into Java per sample.
static int uploadSmoothingSeconds=0;

//Mirrors GlucoseSmoothing.smoothLane: complete windows use their centred mean;
//when a series boundary clips the window, a degree-1 time regression is evaluated
//at the sample timestamp and clamped to the measured range. Returns 0 (meaning
//"keep the stored value") when smoothing is off or fewer than two valid samples
//fall in the window. Polls are time-ordered, so an empty slot or a sample past the
//window ends the walk.
template <class Getvalue>
static int smoothPollWindow(std::span<const ScanData> gdata,const int pos,const int smoothingSeconds,Getvalue getvalue) {
    if(smoothingSeconds<=0||pos<0||pos>=(int)gdata.size())
        return 0;
    const uint32_t tim=gdata[pos].gettime();
    const uint32_t half=(uint32_t)smoothingSeconds/2;
    if(!tim||!half||getvalue(pos)<=0)
        return 0;
    const uint64_t minTime=tim>=half?tim-half:0;
    const uint64_t maxTime=(uint64_t)tim+half;
    double sumX=0.0;
    double sumY=0.0;
    double sumXX=0.0;
    double sumXY=0.0;
    int count=0;
    int measuredMin=INT_MAX;
    int measuredMax=INT_MIN;
    bool leftClipped=false;
    bool rightClipped=false;
    int i=pos;
    for(;i>=0;--i) {
        const uint32_t eltime=gdata[i].gettime();
        if(!eltime) {
            leftClipped=true;
            break;
            }
        if(eltime<minTime)
            break;
        if(const int val=getvalue(i);val>0) {
            const double x=(double)((int64_t)eltime-(int64_t)tim);
            sumX+=x;
            sumY+=val;
            sumXX+=x*x;
            sumXY+=x*val;
            measuredMin=std::min(measuredMin,val);
            measuredMax=std::max(measuredMax,val);
            ++count;
            }
        }
    if(i<0)
        leftClipped=gdata.empty()||gdata.front().gettime()>minTime;
    i=pos+1;
    for(;i<(int)gdata.size();++i) {
        const uint32_t eltime=gdata[i].gettime();
        if(!eltime) {
            rightClipped=true;
            break;
            }
        if(eltime>maxTime)
            break;
        if(const int val=getvalue(i);val>0) {
            const double x=(double)((int64_t)eltime-(int64_t)tim);
            sumX+=x;
            sumY+=val;
            sumXX+=x*x;
            sumXY+=x*val;
            measuredMin=std::min(measuredMin,val);
            measuredMax=std::max(measuredMax,val);
            ++count;
            }
        }
    if(i>=(int)gdata.size())
        rightClipped=gdata.empty()||gdata.back().gettime()<maxTime;
    if(count<=1)
        return 0;
    if(!leftClipped&&!rightClipped)
        return (int)lround(sumY/count);

    const double denominator=count*sumXX-sumX*sumX;
    if(denominator<=1e-12)
        return (int)lround(sumY/count);
    const double slope=(count*sumXY-sumX*sumY)/denominator;
    const double fitted=(sumY-slope*sumX)/count;
    if(!std::isfinite(fitted))
        return (int)lround(sumY/count);
    return (int)lround(std::clamp(fitted,(double)measuredMin,(double)measuredMax));
    }

//Deliberately never calls ScanData::valid(): that patches a zero timestamp from the
//preceding entry as a side effect, which a read-only averaging pass must not do.
static int smoothedUploadMgdl(std::span<const ScanData> gdata,const int pos,const int smoothingSeconds) {
    // A resolved primary already matches live publishing. Keep the upstream
    // final value in both upload paths, even when stock history is smoothed.
    if(pos<0||pos>=(int)gdata.size()||gdata[pos].hasResolvedGlucose())
        return 0;
    return smoothPollWindow(gdata,pos,smoothingSeconds,[gdata,pos](const int i) {
        // An upgrade can leave both stock and final samples in this window.
        // Average only the representation to which the caller's calibration applies.
        if(gdata[i].hasResolvedGlucose()!=gdata[pos].hasResolvedGlucose())
            return 0;
        const int g=gdata[i].getmgdL();
        return (g>0&&g<552)?g:0;
        });
    }

//getRawForPoll indexes by pointer offset into the polls array, which is exactly what
//gdata spans here, so neighbouring raw values line up with their auto counterparts.
static int smoothedUploadRaw(const SensorGlucoseData *sens,std::span<const ScanData> gdata,const int pos,const int smoothingSeconds) {
    return smoothPollWindow(gdata,pos,smoothingSeconds,[sens,gdata](const int i) {
        return (int)sens->getRawForPoll(&gdata[i]);
        });
    }

//The mg/dL the reading at pos is uploaded with, by both entry formats: the stored value smoothed
//and calibrated, then resolved by NightscoutCalibration to the lane and calibration the sensor's
//view mode selects.
//Average before calibrating, not after: calibrateONE is affine in the value, so this yields the
//same series the app's own smoothed display and broadcasts carry. getRawForPoll indexes by pointer
//offset from the polls base, so it is handed the stored reading, never the patched copy.
static int uploadValueMgdl(SensorGlucoseData *sens,const char *sensornameStr,std::span<const ScanData> gdata,const int pos,const int smoothingSeconds=uploadSmoothingSeconds) {
    const ScanData &item=gdata[pos];
    const int rawSmoothed=smoothedUploadRaw(sens,gdata,pos,smoothingSeconds);
    const int rawCurrent=rawSmoothed>0?rawSmoothed:sens->getRawForPoll(&item);
    ScanData smoothed=item;
    if(const int avg=smoothedUploadMgdl(gdata,pos,smoothingSeconds);avg>0)
        smoothed.setmgdL(avg);
    int autoMgdl=smoothed.getmgdL();
    if(double calibrated=calibrateONEtest(sens,smoothed);!isnan(calibrated))
        autoMgdl=(int)round(calibrated);
    const int mgdL=getNightscoutCalibrationOverrideForItem(sens,sensornameStr,autoMgdl,rawCurrent,
        item.gettime()*1000LL,item.hasResolvedGlucose());
    return mgdL>0?mgdL:autoMgdl;
    }

//Delta and direction for the reading at pos, uploaded with value `mgdL`. With smoothing on for sent
//readings the value is smoothed, but the stored rate is the sensor's own or one derived at ingest
//from two unsmoothed readings four minutes apart. On a noisy 1-minute stream that rate swings up
//and down while the values it goes out with rise steadily. Every other exchange output takes its
//arrow from the smoothed series (CurrentDisplaySource.resolveArrowRate), so the rate is derived
//here from the values actually uploaded, over the span derivechangeforsample uses: the same lane
//and calibration as the sgv, whichever the view mode selects. Final values supplied by another
//app are never smoothed, so they keep their stored rate.
static float uploadChange(SensorGlucoseData *sens,const char *sensornameStr,std::span<const ScanData> gdata,const int pos,const int mgdL,const int smoothingSeconds=uploadSmoothingSeconds) {
    const ScanData &item=gdata[pos];
    if(smoothingSeconds<=0||item.hasResolvedGlucose()||pos<=0||mgdL<=0)
        return effectivechange(gdata,pos,item);
    const uint32_t tim=item.gettime();
    for(int i=pos-1;i>=0;--i) {
        const ScanData &prev=gdata[i];
        const uint32_t prevtime=prev.gettime();
        const int prevmgdl=prev.getmgdL();
        if(!prevtime||prevmgdl<=0||prevmgdl>=552||tim<=prevtime)
            continue;
        if(tim-prevtime>maxderivegapsecs)
            break;
        if(tim-prevtime<minderivegapsecs||prev.hasResolvedGlucose())
            continue;
        const float rate=deriveChangeMgdlPerMinute(uploadValueMgdl(sens,sensornameStr,gdata,i,smoothingSeconds),prevtime,mgdL,tim);
        if(!std::isnan(rate))
            return rate;
        }
    return effectivechange(gdata,pos,item);
    }

//gdata/pos locate item inside the poll series so a rate can be derived when the driver reported
//none (AiDex, Libre 3 backfill). Without it those sensors upload direction:"" and delta:0 forever.
template <class T> int mkuploaditem(SensorGlucoseData *sens,char *buf,const sensorname_t *sensorname,const T &item,std::span<const ScanData> gdata,const int pos,const bool trailingComma=true) {
    const time_t tim=item.gettime();
    const std::string_view sensornameView=fixedsensorview(sensorname);
    char sensornameStr[64];
    copyfixedsensorname(sensornameStr,sizeof(sensornameStr),sensorname);
    const int mgdL=uploadValueMgdl(sens,sensornameStr,gdata,pos);
    const float change=uploadChange(sens,sensornameStr,gdata,pos,mgdL);
    const std::string_view directionlabel=getdeltaname(change);
    double delta=getdelta(change);
    char *out=buf;
    addar(out,R"({"type":"sgv","device":")");
    addjsonescaped(out,sensornameView);
    addar(out,R"(","dateString":")");
    addNightscoutDateString(out,tim);
    addar(out,R"(","date":)");
    addjsonint(out,tim*1000LL);
    addar(out,R"(,"sgv":)");
    addjsonint(out,mgdL);
    addar(out,R"(,"delta":)");
    addjsonfixed3(out,delta);
    addar(out,R"(,"direction":")");
    addjsonescaped(out,directionlabel);
    addar(out,R"(","noise":1,"filtered":)");
    addjsonint(out,mgdL*1000LL);
    addar(out,R"(,"unfiltered":)");
    addjsonint(out,mgdL*1000LL);
    addar(out,R"(,"rssi":100)");
    addar(out,R"(,"identifier":")");
    out+=mksgvidentifier(out,sens->sensid(),tim);
    addar(out,R"(")");
    if(trailingComma)
        addar(out,R"(},)");
    else
        addar(out,R"(})");
    return out-buf;
    }
/*
template <class T> int mkuploaditemv3(SensorGlucoseData *sens,char *buf,const char *sensorname,const T &item) {
    const time_t tim=item.gettime();
    if(double calibrated=calibrateONEtest(sens,*item),!isnan(calibrated)) {
        mgdL=(int)round(calibrated);
         }
    else
        mgdL=item.getmgdL();
    float change= item.getchange();
    const char * directionlabel=getdeltaname(change).data();
    double delta=getdelta(change);
    char timestr[50];
    Tdatestring(tim,timestr);

    return sprintf(buf,R"({"type":"sgv","device":"%s","dateString":"%s","date":%lld,"sgv":%d,"delta":%.3f,"direction":"%s","noise":1,"filtered":%d,"unfiltered":%d,"rssi":100},)",sensorname,timestr,tim*1000LL,mgdL,delta,directionlabel,mgdL*1000,mgdL*1000);

    }
*/
extern  const int nighttimeback;
const int nighttimeback=60*60*24*30;

static bool uploadRecentV1(const int sensorid,SensorGlucoseData *sens,const sensorname_t *sensorname,std::span<const ScanData> gdata,const uint32_t mintime) {
    for(int iter=gdata.size()-1;iter>=0;--iter) {
        const ScanData &el=gdata[iter];
        if(!el.valid(iter) || el.gettime()<=mintime || isThinnedOutUpload(gdata,iter))
            continue;
        //Not pruned here: the newest reading is far ahead of the cursor, and a range is only
        //finished with once the cursor has passed it.
        if(isRecentNightUploadCovered(sensorid,el.gettime()))
            return true;
        char buf[512];
        char *ptr=buf;
        *ptr++='[';
        ptr+=mkuploaditem(sens,ptr,sensorname,el,gdata,iter,false);
        *ptr++=']';
        *ptr='\0';
        const int res=nightuploadEntries(buf,ptr-buf);
        if(!isNightUploadAccepted(res))
            return false;
        rememberRecentNightUpload(sensorid,el.gettime(),previousUploadTime(gdata,iter,mintime));
        return true;
        }
    return true;
    }

/* Whether a live reading, or the end of the thread, is waiting. Asked after every request that
   went out, so a pass over a long history gives way within one request. Defined next to the
   condition it reads. */
static bool liveWakePending();

/* The server rejected an array of readings because one of them is already there. Send them one
   by one instead, each its own request and each a place to give way to a live reading: up to
   120 of them would otherwise go out before it. The cursor moves with every reading, so a pass
   that stops here starts at the next one. */
static nightscout_backlog::Turn uploadV1ChunkIndividually(const int sensorid,SensorGlucoseData *sens,const sensorname_t *sensorname,std::span<const ScanData> gdata,const int startiter,const int chunkend,const uint32_t mintime,const NightscoutHistoryProgress::Batch &batch) {
    using namespace nightscout_backlog;
    return drainEach(startiter,chunkend,
        [&]()->int {return loadNightiter(sens);},
        [&](const int iter)->Item {
            const ScanData &el=gdata[iter];
            if(!el.valid(iter) || el.gettime()<=mintime || isThinnedOutUpload(gdata,iter))
                return Item::skip;
            pruneRecentNightUpload(sensorid,el.gettime());
            if(isRecentNightUploadCovered(sensorid,el.gettime()))
                return Item::covered;
            char buf[512];
            char *ptr=buf;
            *ptr++='[';
            ptr+=mkuploaditem(sens,ptr,sensorname,el,gdata,iter,false);
            *ptr++=']';
            *ptr='\0';
            const int res=nightuploadEntries(buf,ptr-buf);
            return isNightUploadAccepted(res)?Item::sent:Item::refused;
            },
        [&](const int next) {advanceNightiter(sens,batch,next);},
        [&] {return liveWakePending() || nightHistoryChanged(sens,batch);});
    }

static const char *writeNightscoutV3UploadEntry(char *buf,SensorGlucoseData *sens,const sensorname_t *sensorname,const ScanData *el,std::span<const ScanData> gdata,const int pos,const int smoothingSeconds=uploadSmoothingSeconds) {
extern char * writev3entry(char *outin,const ScanData *val, const sensorname_t *sensorname,bool server=true,
	const std::string_view &uploadid={});
    char sensornameStr[64];
    copyfixedsensorname(sensornameStr,sizeof(sensornameStr),sensorname);
    const int mgdL=uploadValueMgdl(sens,sensornameStr,gdata,pos,smoothingSeconds);
    ScanData outel=*el;
    outel.setmgdL(mgdL);
    outel.ch=uploadChange(sens,sensornameStr,gdata,pos,mgdL,smoothingSeconds);
    return writev3entry(buf,&outel,sensorname,false,sens->sensid());
    }

#ifdef WEAROS
// The standalone outbox writes the same SGV and identifier as the native V3
// uploader. The driver supplies only a just-accepted local sample, never a
// time range or a list of mirrored readings.
extern "C" JNIEXPORT jstring JNICALL fromjava(wearNightscoutEntry)
        (JNIEnv *env,jclass,jstring sensorName,jlong timeSec) {
    if(!sensors||!sensorName||timeSec<=0||timeSec>UINT32_MAX)
        return nullptr;
    const char *name=env->GetStringUTFChars(sensorName,nullptr);
    if(!name)
        return nullptr;
    std::lock_guard guard(SensorGlucoseData::pollWriteMutex());
    SensorGlucoseData *sens=sensors->getSensorData(name);
    if(!sens)
        sens=sensors->gethistshort(name);
    env->ReleaseStringUTFChars(sensorName,name);
    if(!sens)
        return nullptr;
    const auto gdata=sens->getPolldata();
    for(int pos=static_cast<int>(gdata.size())-1;pos>=0;--pos) {
        const auto &sample=gdata[pos];
        if(sample.gettime()!=timeSec||!sample.valid(0))
            continue;
        char buf[512];
        const char *end=writeNightscoutV3UploadEntry(buf,sens,sens->shortsensorname(),&sample,gdata,pos,
            getExchangeSmoothingSeconds());
        buf[end-buf]='\0';
        return env->NewStringUTF(buf);
        }
    return nullptr;
    }
#endif

static bool uploadRecentV3(const int sensorid,SensorGlucoseData *sens,const sensorname_t *sensorname,std::span<const ScanData> gdata,const uint32_t mintime) {
    for(int iter=gdata.size()-1;iter>=0;--iter) {
        const ScanData &el=gdata[iter];
        if(!el.valid(iter) || el.gettime()<=mintime || isThinnedOutUpload(gdata,iter))
            continue;
        //Not pruned here: the newest reading is far ahead of the cursor, and a range is only
        //finished with once the cursor has passed it.
        if(isRecentNightUploadCovered(sensorid,el.gettime()))
            return true;
        char buf[320];
        const char *ptr=writeNightscoutV3UploadEntry(buf,sens,sensorname,&el,gdata,iter);
        const int res=nightuploadEntries3(buf,ptr-buf);
        if(!isNightUploadAccepted(res))
            return false;
        rememberRecentNightUpload(sensorid,el.gettime(),previousUploadTime(gdata,iter,mintime));
        return true;
        }
    return true;
    }

static bool isNightscoutFollowerName(const std::string_view id) {
    constexpr std::string_view prefix{"NSF-"};
    return id.size()>=prefix.size()&&id.substr(0,prefix.size())==prefix;
    }

/* A Nightscout follower's readings were read from Nightscout. Upload and Follow are exclusive,
   so in Upload mode they are only what is left over from following: posting them sends the
   server its own readings back under this phone's device name, and a Resend posts all of them. */
static bool isNightscoutFollowerSensor(const SensorGlucoseData *sens) {
    return sens && isNightscoutFollowerName(sens->sensid());
    }

static nightscout_backlog::SensorSlotMeta inspectNightSensorSlot(const int sensorid) {
    nightscout_backlog::SensorSlotMeta meta{};
    if(sensorid<0||sensorid>sensors->last())
        return meta;
    const sensor *s=sensors->getsensor(sensorid);
    if(!s||s->name[0]=='\0')
        return meta;
    meta.populated=true;
    meta.follower=isNightscoutFollowerName(s->fullname());
    return meta;
    }

//Read-only: never calls ScanData::valid(), which patches a zero timestamp as a side effect.
static uint32_t validPollTimeAt(std::span<const ScanData> gdata,const int pos) {
    if(pos<0||pos>=static_cast<int>(gdata.size()))
        return 0;
    const ScanData &el=gdata[pos];
    const uint32_t tim=el.gettime();
    const int g=el.getmgdL();
    return (g>0&&g<552&&el.getid()>=0&&el.getid()<maxminutes&&tim>1598911200u&&tim<2145909600u)?tim:0;
    }

static uint32_t maxValidPollTime(std::span<const ScanData> gdata,const int startpos=0) {
    const int len=static_cast<int>(gdata.size());
    const int begin=std::clamp(startpos,0,len);
    return nightscout_backlog::maxValidTimeInRange(begin,len,[&](const int i) {
        return validPollTimeAt(gdata,i);
        });
    }

static const char *sensorFamilyLabel(const SensorGlucoseData *sens) {
    if(!sens||!sens->getinfo())
        return "unloaded";
    if(sens->isLibre3())
        return "libre3";
    if(sens->isDexcom())
        return "dexcom";
    if(sens->isSibionics())
        return "sibionics";
    if(sens->isAccuChek())
        return "accu";
    if(sens->isAir())
        return "air";
    if(sens->getinfo()->aidex)
        return "aidex";
    if(sens->getinfo()->managedFamilyCode()!=0)
        return "managed";
    return "libre2";
    }

namespace {
struct NightscoutSlotDiag {
    int slot=-1;
    char id[sensornamelen+1]{};
    const char *family="unloaded";
    unsigned managedFamily=0;
    int finished=0;
    int pollCount=-1;
    uint32_t newestPoll=0;
    int nightiter=-1;
    const char *reason="";
    bool ancient=false;
};

struct NightscoutSelectionDiag {
    bool useV3=false;
    int last=-1;
    uint32_t mintime=0;
    int prevNightSensor=0;
    bool didReset=false;
    bool revisit=false;
    int staleCount=0;
    int emptyCount=0;
    std::vector<NightscoutSlotDiag> slots;

    static void copyId(char (&dest)[sensornamelen+1],std::string_view src) {
        const size_t n=std::min(src.size(),static_cast<size_t>(sensornamelen));
        if(n>0)
            memcpy(dest,src.data(),n);
        dest[n]='\0';
        }

    void recordSkip(const int sensorid,const nightscout_backlog::SlotDecision decision) {
        using nightscout_backlog::SlotDecision;
        if(decision==SlotDecision::skipEmpty) {
            ++emptyCount;
            return;
            }
        const sensor *s=(sensorid>=0&&sensorid<=sensors->last())?sensors->getsensor(sensorid):nullptr;
        NightscoutSlotDiag entry{};
        entry.slot=sensorid;
        if(s) {
            copyId(entry.id,s->fullname());
            entry.finished=s->finished;
            entry.newestPoll=s->endtime;
            }
        entry.reason="follower";
        slots.push_back(entry);
        }

    void recordVisited(const int sensorid,const SensorGlucoseData *sens,const int pollCount,
                       const uint32_t newestPoll,const int nightiter,const char *reason,
                       const bool ancient=false) {
        const sensor *s=(sensorid>=0&&sensorid<=sensors->last())?sensors->getsensor(sensorid):nullptr;
        NightscoutSlotDiag entry{};
        entry.slot=sensorid;
        if(sens) {
            copyId(entry.id,sens->sensid());
            entry.family=sensorFamilyLabel(sens);
            if(const auto *info=sens->getinfo())
                entry.managedFamily=info->managedFamilyCode();
            }
        else if(s) {
            copyId(entry.id,s->fullname());
            }
        if(s)
            entry.finished=s->finished;
        entry.pollCount=pollCount;
        entry.newestPoll=newestPoll;
        entry.nightiter=nightiter;
        entry.reason=reason;
        entry.ancient=ancient;
        if(ancient)
            ++staleCount;
        slots.push_back(entry);
        }

    static uint8_t reasonBucket(const char *reason) {
        if(!strcmp(reason,"sent")||!strcmp(reason,"caught_up")||!strcmp(reason,"covered")||
           !strcmp(reason,"thinned")||!strcmp(reason,"interrupted"))
            return 1;
        if(!strcmp(reason,"stale_only"))
            return 3;
        if(!strcmp(reason,"follower"))
            return 4;
        if(!strcmp(reason,"no_polls"))
            return 5;
        if(!strcmp(reason,"cursor_beyond_data"))
            return 6;
        if(!strcmp(reason,"all_filtered"))
            return 7;
        if(!strcmp(reason,"unreadable"))
            return 8;
        if(!strcmp(reason,"failed"))
            return 9;
        return 10;
        }

    uint64_t structuralDigest() const {
        uint64_t h=14695981039346656037ULL;
        auto mix=[&](uint64_t v) {
            h^=v;
            h*=1099511628211ULL;
            };
        mix(static_cast<uint64_t>(useV3?3:1));
        mix(static_cast<uint64_t>(last));
        mix(static_cast<uint64_t>(emptyCount));
        for(const auto &entry:slots) {
            mix(static_cast<uint64_t>(entry.slot));
            for(const char *p=entry.id;*p;++p)
                mix(static_cast<uint64_t>(static_cast<unsigned char>(*p)));
            mix(0xffu);
            mix(static_cast<uint64_t>(entry.finished));
            mix(static_cast<uint64_t>(reasonBucket(entry.reason)));
            }
        return h;
        }

    void emitIfNotable(const nightscout_backlog::Pass pass) const {
        // Uploader thread only.
        static uint64_t lastDigest=0;
        static bool hasDigest=false;
        if(pass==nightscout_backlog::Pass::interrupted&&!didReset&&!revisit&&prevNightSensor==0)
            return;
        const uint64_t digest=structuralDigest();
        const bool changed=!hasDigest||digest!=lastDigest;
        if(!didReset&&!revisit&&prevNightSensor==0&&!changed)
            return;
        lastDigest=digest;
        hasDigest=true;
        LOGGER("Nightscout select api=%s last=%d mintime=%u nightsensor=%d->0 resend=%d revisit=%d stale=%d empty=%d\n",
               useV3?"v3":"v1",last,mintime,prevNightSensor,didReset?1:0,revisit?1:0,
               staleCount,emptyCount);
        int activeLogged=0;
        int ancientLogged=0;
        constexpr int maxActiveLines=32;
        constexpr int maxAncientLines=4;
        for(const auto &entry:slots) {
            if(entry.ancient) {
                if(ancientLogged>=maxAncientLines)
                    continue;
                ++ancientLogged;
                }
            else {
                if(activeLogged>=maxActiveLines)
                    continue;
                ++activeLogged;
                }
            LOGGER("Nightscout slot=%d id=%s fam=%s/%u fin=%d polls=%d newest=%u nightiter=%d reason=%s\n",
                   entry.slot,entry.id,entry.family,entry.managedFamily,entry.finished,
                   entry.pollCount,entry.newestPoll,entry.nightiter,entry.reason);
            }
        }
};
} // namespace

/* One pass over every eligible sensor, newest numeric slot first. It ends early, as
   interrupted, when a live reading is waiting: the cursors are stored per sensor as each
   reading is accepted, so the next pass picks the history up where this one stopped. */
static nightscout_backlog::Pass uploadCGM3(const bool prioritizeRecent=false,const bool didReset=false) {
    using namespace nightscout_backlog;
    LOGSTRING("upload\n");
    uploadSmoothingSeconds=getExchangeSmoothingSeconds();
    uploadIntervalSeconds=getExchangeOutputIntervalSeconds();
    int last=sensors->last();
    if(last<0) {
        LOGAR("No sensors");
        return Pass::done;
        }
    time_t nu=time(nullptr);
    uint32_t mintime=nu-nighttimeback;
    const int prevNightSensor=settings->data()->nightsensor;
    const bool revisit=NightscoutHistoryProgress::takeWindowRevisit();
    if(prevNightSensor!=0)
        settings->data()->nightsensor=0;

    NightscoutSelectionDiag diag{true,last,mintime,prevNightSensor,didReset,revisit};
    const Pass pass=sweepSensors(last,inspectNightSensorSlot,[&](const int sensorid)->Turn {
        SensorGlucoseData *sens=sensors->getSensorData(sensorid);
        if(!sens || !sens->getinfo()) {
            diag.recordVisited(sensorid,sens,-1,0,-1,"unreadable");
            return Turn::idle;
            }
        if(isNightscoutFollowerSensor(sens)) {
            diag.recordVisited(sensorid,sens,-1,0,-1,"follower");
            return Turn::idle;
            }
        const auto batch=beginNightHistory(sens,sensorid);
        std::span<const ScanData> gdata=sens->getPolldata();
        const sensorname_t *sensorname=sens->shortsensorname();
        const int len=static_cast<int>(gdata.size());
        const int positer=batch.start;
        LOGGER("%d: positer=%d\n",sensorid,positer);
        if(len==0) {
            diag.recordVisited(sensorid,sens,len,0,positer,"no_polls");
            return Turn::idle;
            }
        const int left=len-positer;
        if(left<0) {
            diag.recordVisited(sensorid,sens,len,validPollTimeAt(gdata,len-1),positer,"cursor_beyond_data");
            return Turn::idle;
            }
        if(left==0) {
            diag.recordVisited(sensorid,sens,len,validPollTimeAt(gdata,len-1),positer,"caught_up");
            return Turn::idle;
            }
        const uint32_t maxTail=maxValidPollTime(gdata,positer);
        if(maxTail==0) {
            const uint32_t approxLast=positer>0?validPollTimeAt(gdata,positer-1):0;
            diag.recordVisited(sensorid,sens,len,approxLast,positer,positer==0?"no_polls":"caught_up");
            return Turn::idle;
            }
        if(maxTail<=mintime) {
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"stale_only",true);
            return Turn::idle;
            }
        if(prioritizeRecent && left>1 && !uploadRecentV3(sensorid,sens,sensorname,gdata,mintime)) {
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"failed");
            return Turn::failed;
            }
        bool sawCovered=false;
        bool sawThinned=false;
        const auto turn=drainEach(positer,len,
            [&]()->int {return loadNightiter(sens);},
            [&](const int pos)->Item { //Geen overlappende data?
                const ScanData *el= &gdata[pos];
                if(!(el->valid(pos)&&el->gettime()>mintime))
                    return Item::skip;
                if(isThinnedOutUpload(gdata,pos)) {
                    sawThinned=true;
                    return Item::skip;
                    }
                pruneRecentNightUpload(sensorid,el->gettime());
                if(isRecentNightUploadCovered(sensorid,el->gettime())) {
                    sawCovered=true;
                    return Item::covered;
                    }
                constexpr const int max3entry=320;
                char buf[max3entry];
                const char *ptr=writeNightscoutV3UploadEntry(buf,sens,sensorname,el,gdata,pos);
                const int buflen=ptr-buf;
                logwriter(buf,buflen);
                auto res=nightuploadEntries3(buf,buflen);
                if(isNightUploadAccepted(res))
                    return Item::sent;
                LOGSTRING("nightupload failure\n");
                return Item::refused;
                },
            [&](const int next) {advanceNightiter(sens,batch,next);},
            [&] {return liveWakePending() || nightHistoryChanged(sens,batch);});
        const Turn finalTurn=(turn!=Turn::failed && nightHistoryChanged(sens,batch))?Turn::interrupted:turn;
        if(finalTurn==Turn::failed)
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"failed");
        else if(finalTurn==Turn::interrupted)
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"interrupted");
        else if(finalTurn==Turn::busy)
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"sent");
        else if(sawCovered)
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"covered");
        else if(sawThinned)
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"thinned");
        else
            diag.recordVisited(sensorid,sens,len,maxTail,positer,"all_filtered");
        return finalTurn;
        },[&](const int sensorid,const SensorSlotMeta &,const SlotDecision decision) {
            diag.recordSkip(sensorid,decision);
        });
    diag.emitIfNotable(pass);
    return pass;
    }
static nightscout_backlog::Pass uploadCGM(const bool prioritizeRecent=false,const bool didReset=false) {
    using namespace nightscout_backlog;
    LOGSTRING("upload\n");
    uploadSmoothingSeconds=getExchangeSmoothingSeconds();
    uploadIntervalSeconds=getExchangeOutputIntervalSeconds();
    int last=sensors->last();
    if(last<0) {
        LOGAR("No sensors");
        return Pass::done;
        }
    time_t nu=time(nullptr);
    uint32_t mintime=nu-nighttimeback;
    const int prevNightSensor=settings->data()->nightsensor;
    const bool revisit=NightscoutHistoryProgress::takeWindowRevisit();
    if(prevNightSensor!=0)
        settings->data()->nightsensor=0;
    constexpr const int itemsize=512;
    constexpr const int maxuploaditems=120;

    NightscoutSelectionDiag diag{false,last,mintime,prevNightSensor,didReset,revisit};
    const Pass pass=sweepSensors(last,inspectNightSensorSlot,[&](const int sensorid)->Turn {
        SensorGlucoseData *sens=sensors->getSensorData(sensorid);
        if(!sens || !sens->getinfo()) {
            diag.recordVisited(sensorid,sens,-1,0,-1,"unreadable");
            return Turn::idle;
            }
        if(isNightscoutFollowerSensor(sens)) {
            diag.recordVisited(sensorid,sens,-1,0,-1,"follower");
            return Turn::idle;
            }
        const auto batch=beginNightHistory(sens,sensorid);
        std::span<const ScanData> gdata=sens->getPolldata();
        const sensorname_t *sensorname=sens->shortsensorname();
        const int totallen=static_cast<int>(gdata.size());
        const int positer=batch.start;
        LOGGER("%d: positer=%d\n",sensorid,positer);
        if(totallen==0) {
            diag.recordVisited(sensorid,sens,totallen,0,positer,"no_polls");
            return Turn::idle;
            }
        const int left=totallen-positer;
        if(left<0) {
            diag.recordVisited(sensorid,sens,totallen,validPollTimeAt(gdata,totallen-1),positer,"cursor_beyond_data");
            return Turn::idle;
            }
        if(left==0) {
            diag.recordVisited(sensorid,sens,totallen,validPollTimeAt(gdata,totallen-1),positer,"caught_up");
            return Turn::idle;
            }
        const uint32_t maxTail=maxValidPollTime(gdata,positer);
        if(maxTail==0) {
            const uint32_t approxLast=positer>0?validPollTimeAt(gdata,positer-1):0;
            diag.recordVisited(sensorid,sens,totallen,approxLast,positer,positer==0?"no_polls":"caught_up");
            return Turn::idle;
            }
        if(maxTail<=mintime) {
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"stale_only",true);
            return Turn::idle;
            }
        if(prioritizeRecent && left>1 && !uploadRecentV1(sensorid,sens,sensorname,gdata,mintime)) {
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"failed");
            return Turn::failed;
            }
        bool sawCovered=false;
        bool sawThinned=false;
        const Turn turn=drainChunks(positer,totallen,
            [&]()->int {return loadNightiter(sens);},
            [&](const int pos)->int {return pos<120?40:maxuploaditems;},
            [&](const int pos,const int chunkend)->Chunk {
                const int chunkitems=chunkend-pos;
                const int arraysize=3+chunkitems*itemsize;
                LOGGER("arraysize=%d\n",arraysize);
                char  *start=new(std::nothrow)  char[arraysize];
                if(!start) {
                    LOGGER("new char[%d] failed\n",arraysize);
                    return Chunk::refused;
                    }
                unique_ptr<char[]> destruct(start);
                char *ptr=start;
                *ptr++='[';
                for(int iter=pos;iter<chunkend;iter++) { //Geen overlappende data?
                    const ScanData &el= gdata[iter];
                    if(el.valid(iter)&&el.gettime()>mintime) {
                        if(isThinnedOutUpload(gdata,iter)) {
                            sawThinned=true;
                            continue;
                            }
                        pruneRecentNightUpload(sensorid,el.gettime());
                        if(isRecentNightUploadCovered(sensorid,el.gettime())) {
                            sawCovered=true;
                            continue;
                            }
                        ptr+=mkuploaditem(sens,ptr,sensorname,el,gdata,iter,true);
                        }
                    }
                LOGGER("%d new positer=%d\n",sensorid,chunkend);
                if(ptr>(start+1)) {
                    ptr[-1]=']';
                    *ptr='\0';
                    int datalen=ptr-start;
                    LOGGER("%d: UPLOADER #%d\n",sensorid,datalen);
                    LOGGERN(start,datalen);
                    const int res = nightuploadEntries(start,datalen);
                    if(isNightUploadSuccess(res)) {
                        LOGGER("%d nightupload Success\n",sensorid);
                        LOGGER("%d saved nightiter=%d\n", sensorid,chunkend);
                        return Chunk::sent;
                        }
                    if(res==HTTP_CONFLICT) {
                        LOGGER("%d nightupload conflict, sending individually\n",sensorid);
                        return Chunk::conflict;
                        }
                    LOGGER("nightupload failure code=%d\n",res);
                    LOGSTRING("nightupload failure\n");
                    return Chunk::refused;
                    }
                LOGGER("ADDED nothing %d new positer=%d\n",sensorid,chunkend);
                return Chunk::nothing;
                },
            [&](const int pos,const int chunkend)->Turn {
                return uploadV1ChunkIndividually(sensorid,sens,sensorname,gdata,pos,chunkend,mintime,batch);
                },
            [&](const int next) {advanceNightiter(sens,batch,next);},
            [&] {return liveWakePending() || nightHistoryChanged(sens,batch);});
        const Turn finalTurn=(turn!=Turn::failed && nightHistoryChanged(sens,batch))?Turn::interrupted:turn;
        if(finalTurn==Turn::failed)
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"failed");
        else if(finalTurn==Turn::interrupted)
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"interrupted");
        else if(finalTurn==Turn::busy)
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"sent");
        else if(sawCovered)
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"covered");
        else if(sawThinned)
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"thinned");
        else
            diag.recordVisited(sensorid,sens,totallen,maxTail,positer,"all_filtered");
        return finalTurn;
        },[&](const int sensorid,const SensorSlotMeta &,const SlotDecision decision) {
            diag.recordSkip(sensorid,decision);
        });
    diag.emitIfNotable(pass);
    return pass;
    }

#include "datbackup.hpp"
Backup::condvar_t  uploadercondition;
static std::atomic<bool> uploaderrunning{false};
static std::atomic<bool> uploaderthreadstarted{false};

/* Looked at, not taken: the wake stays set for the loop in uploaderthread() to act on. Only a
   live reading and the end of the thread cut a pass short. A Resend or a journal entry does
   not: they ask for more work, not for the work in progress to stop. */
static bool liveWakePending() {
    std::lock_guard<std::mutex> lck(uploadercondition.backupmutex);
    return (uploadercondition.dobackup&(Backup::wakestream|Backup::wakeend))!=0;
    }

extern bool networkpresent;

extern bool uploadtreatments(bool);
static bool uploadJournalTreatmentsViaJava(bool useV3) {
    if(nightpostclass==nullptr)
        return true;
    auto env=getenv();
    if(env==nullptr)
        return true;
    const static jmethodID mid=env->GetStaticMethodID(nightpostclass,"uploadJournalTreatments","(Z)Z");
    if(mid==nullptr) {
        if(env->ExceptionCheck())
            env->ExceptionClear();
        return true;
        }
    const jboolean res=env->CallStaticBooleanMethod(nightpostclass,mid,(jboolean)useV3);
    if(env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return false;
        }
    return res==JNI_TRUE;
    }
/* What a failed pass wants tried again, how long the treatments branch waits before it does,
   and when that wait is up. The wait needs its own clock: waitmin only applies when this
   thread actually sleeps, and with a sensor streaming it is woken every minute, so a backoff
   expressed as a sleep would throttle nothing at all. Only the uploader thread touches these. */
static uintptr_t retrypending=0;
static int treatmentbackoffmin=0;
static std::chrono::steady_clock::time_point treatmentnextattempt{};

static void uploaderthread() {
    int waitmin=0;
    bool glucosefailed=false;
    retrypending=0;
    treatmentbackoffmin=0;
    treatmentnextattempt=std::chrono::steady_clock::time_point{};
    uploaderrunning=true;
    lastNightUploadWaitMinutes = waitmin;
    const char view[]{"UPLOADER"};
    LOGGERN(view,sizeof(view)-1);
       prctl(PR_SET_NAME, view, 0, 0, 0);

    while(true) {

          if(!networkpresent||!uploadercondition.dobackup) {
            if(!networkpresent) {
                waitmin=60;
                lastNightUploadWaitMinutes = waitmin;
                }
                std::unique_lock<std::mutex> lck(uploadercondition.backupmutex);
            LOGGER("UPLOADER before lock waitmin=%d\n",waitmin);
             auto now = std::chrono::system_clock::now();
            /* The mask is asked about again here, holding the lock. It was read without it
               above, so a wake landing in between set its bit, called notify_one with nobody
               waiting yet, and was then slept through for as long as the wait lasts. That is
               a request to send now, answered hours later or not at all. */
            #ifndef NOLOG
            auto status=
            #endif
                        uploadercondition.backupcond.wait_until(lck, now + std::chrono::minutes(waitmin),
                                [](){ return uploadercondition.dobackup!=0; });
            LOGGER("UPLOADER after lock %stimeout\n",status?"no-":"");
            }
        if(uploadercondition.dobackup&Backup::wakeend) {
            uploadercondition.dobackup=0;
            uploaderrunning=false;
            uploaderthreadstarted=false;
            LOGSTRING("end uploaderthread\n");
            return;
            }
        /* What was asked for, plus what the last pass could not deliver. Clearing dobackup
           used to be the whole of a failed attempt: the branch set waitmin and continued,
           and the pass that woke a quarter of an hour later found the mask empty and did
           nothing at all. The reading stream hides that for glucose by raising wakestream
           every minute; treatments have no such heartbeat, so a backlog sat there until
           something unrelated came along.

           Read and cleared under the same lock the raising side takes: a wake landing
           between the read and the clear would otherwise be wiped out by the clear, and
           since its branch never ran, nothing would carry it forward either. */
        uintptr_t current;
            {
            std::lock_guard<std::mutex> lck(uploadercondition.backupmutex);
            current=(uploadercondition.dobackup|retrypending);
            uploadercondition.dobackup=0;
            }
        retrypending=0;
        const bool didReset=uploaderReset.take();
        if(didReset) {
            reset();
            current|=Backup::wakeall;
            treatmentbackoffmin=0;
            treatmentnextattempt=std::chrono::steady_clock::time_point{};
            }
        bool useV3=settings->data()->nightscoutV3;
        glucosefailed=false;
        const bool prioritizeRecent=(current&Backup::wakestream);
        /* What asks for glucose, and what asks for treatments (a Resend asks for both). */
        constexpr uintptr_t glucosewakes=Backup::wakestream|Backup::wakeall;
        constexpr uintptr_t treatmentwakes=Backup::wakenums|Backup::wakeall|Backup::waketreatments;
        using nightscout_backlog::Pass;
        Pass pass=Pass::done;
        if(current&glucosewakes) {
            pass = useV3?uploadCGM3(prioritizeRecent,didReset):uploadCGM(prioritizeRecent,didReset);
            if(pass==Pass::failed && !useV3 && lastNightUploadCode==404) {
                LOGSTRING("Nightscout v1 endpoint returned 404, retrying with v3\n");
                settings->data()->nightscoutV3 = true;
                settings->updated();
                auto env = getenv();
                makeuploadsecret(env);
                makeuploadurls(env);
                useV3 = true;
                pass = uploadCGM3(prioritizeRecent,didReset);
            }
            /* A pass that gave way for a live reading is not a failure: no back-off and no
               waiting, the wake that stopped it is still set and starts the next pass at once,
               which sends that reading first and then continues the history. */
            glucosefailed=(pass==Pass::failed);
            }
        const bool gavewayforlive=(pass==Pass::interrupted);
        /* Treatments go out one request after another until none is left. After a pass that gave
           way they wait, with the device status, until the pass that sends the live reading is
           over: a new server with a journal to catch up on would otherwise still show the old
           glucose for as many requests as there are treatments. The wakes that asked for them
           are carried to that pass. */
        const bool aside=nightscout_backlog::mayUploadAside(pass);
        retrypending|=nightscout_backlog::carriedAfter(pass,current,glucosewakes,treatmentwakes);
        const auto nowsteady=std::chrono::steady_clock::now();
        const bool treatmentsdue=(nowsteady>=treatmentnextattempt);
        /* Treatments are attempted even when the glucose upload has just failed. They are
           separate endpoints failing for separate reasons, and returning here meant one bad
           reading upload also swallowed the wake a journal entry had raised. */
        if(aside&&(current&treatmentwakes)&&!treatmentsdue) {
            /* Still holding off after a refusal. Keep the reason so it is asked again once
               the hold is up, rather than losing it to this pass. */
            retrypending|=Backup::waketreatments;
            }
        else if(aside&&(current&treatmentwakes)) {
            bool treatmentsOk = uploadJournalTreatmentsViaJava(useV3);
            if(!treatmentsOk && !useV3 && lastNightUploadCode==404) {
                LOGSTRING("Nightscout v1 treatments endpoint returned 404, retrying with v3\n");
                settings->data()->nightscoutV3 = true;
                settings->updated();
                auto env = getenv();
                makeuploadsecret(env);
                makeuploadurls(env);
                useV3 = true;
                treatmentsOk = uploadJournalTreatmentsViaJava(true);
            }
            if(!treatmentsOk) {
                /* Ask again without waiting for anything else to happen, and more slowly
                   each time: an entry the server will never accept must not be retried
                   every quarter of an hour for the rest of the day. */
                retrypending|=Backup::waketreatments;
                treatmentbackoffmin=treatmentbackoffmin?(treatmentbackoffmin<120?treatmentbackoffmin*2:240):15;
                treatmentnextattempt=nowsteady+std::chrono::minutes(treatmentbackoffmin);
                }
            else {
                treatmentbackoffmin=0;
                treatmentnextattempt=std::chrono::steady_clock::time_point{};
                }
            }
        /* Device status is not the treatments endpoint and does not fail with it. Skipping it
           while a treatment is being refused would stop reporting IOB for as long as that
           lasts, which can be indefinitely. A failed reading upload still skips it, as it
           always has: that one shares its endpoint and its answer. */
        if(!glucosefailed&&aside) {
            //Best effort: Java posts this on a bounded, dedicated executor. Its endpoint status never
            //overwrites the primary glucose uploader status or blocks this serialized upload loop.
            uploadDeviceStatus();
            uploadIobDeviceStatus();
            uploadSensorStarts(useV3);
            }
        if(glucosefailed)
            waitmin=lastNightUploadConfigError?1:15;
        else if(gavewayforlive)
            waitmin=0;
        else if(retrypending&Backup::waketreatments)
            /* Never zero while something is carried forward: a wait of nothing with work
               pending is a loop that never sleeps. */
            waitmin=treatmentbackoffmin?treatmentbackoffmin:15;
        else
            waitmin=5*60;
        lastNightUploadWaitMinutes = waitmin;
        }
    }

bool startuploaderthread();
void wakeuploader() {
    bool ready=uploaderrunning.load();
    if(!ready && settings->data()->nightuploadon) {
        auto env=getenv();
        if(env && inituploader(env)) {
            lastNightUploadConfigError = false;
            ready=true;
            }
    }
    if(ready) {
        lastNightUploadWaitMinutes = 0;
        uploadercondition.wakebackup(Backup::wakeall);
        LOGSTRING("Nightscout wake source=full mask=all\n");
    }
    }

/* A journal entry was written, changed or deleted. Its own reason, so treatments no longer
   depend on a number path raising wakenums for reasons of its own. */
void waketreatmentsuploader() {
    bool ready=uploaderrunning.load();
    if(!ready && settings->data()->nightuploadon) {
        auto env=getenv();
        if(env && inituploader(env)) {
            lastNightUploadConfigError = false;
            ready=true;
            }
    }
    if(ready) {
        lastNightUploadWaitMinutes = 0;
        uploadercondition.wakebackup(Backup::waketreatments);
        LOGSTRING("Nightscout wake source=journal mask=treatments\n");
    }
    }

static bool wakestreamuploader(JNIEnv *env,const char *source,const long long timestampMillis) {
    if(!settings->data()->nightuploadon)
        return false;
    bool ready=uploaderrunning.load();
    if(!ready && env && inituploader(env)) {
        lastNightUploadConfigError=false;
        ready=true;
        }
    if(ready) {
        lastNightUploadWaitMinutes=0;
        uploadercondition.wakebackup(Backup::wakestream);
        LOGGER(
            "Nightscout wake source=%.48s timestamp=%lld mask=stream running=%d\n",
            source?source:"native",
            timestampMillis,
            uploaderrunning.load()
        );
        }
    return ready;
    }

void wakestreamuploader() {
    wakestreamuploader(getenv(),"native",0);
    }
extern "C" JNIEXPORT void JNICALL fromjava(wakeuploader) (JNIEnv *env, jclass clazz) {
    wakeuploader();
    } 
extern "C" JNIEXPORT void JNICALL fromjava(waketreatments) (JNIEnv *env, jclass clazz) {
    waketreatmentsuploader();
    } 
extern "C" JNIEXPORT jboolean JNICALL fromjava(wakeNightscoutForLiveReading)
    (JNIEnv *env,jclass clazz,jstring jsource,jlong timestampMillis) {
    const char *source=jsource?env->GetStringUTFChars(jsource,nullptr):nullptr;
    const bool ready=wakestreamuploader(env,source,timestampMillis);
    if(source)
        env->ReleaseStringUTFChars(jsource,source);
    return ready?JNI_TRUE:JNI_FALSE;
    }
extern "C" JNIEXPORT void JNICALL fromjava(resetuploader) (JNIEnv *env, jclass clazz) {
    uploaderReset.request();
    wakeuploader();
    } 

extern "C" JNIEXPORT jint JNICALL fromjava(getnightscoutlastresponsecode) (JNIEnv *env, jclass clazz) {
    return lastNightUploadResponseCode.load();
    }
extern "C" JNIEXPORT jlong JNICALL fromjava(getnightscoutlastattempttime) (JNIEnv *env, jclass clazz) {
    return lastNightUploadAttemptTime.load();
    }
extern "C" JNIEXPORT jlong JNICALL fromjava(getnightscoutlastsuccesstime) (JNIEnv *env, jclass clazz) {
    return lastNightUploadSuccessTime.load();
    }
extern "C" JNIEXPORT jint JNICALL fromjava(getnightscoutretryminutes) (JNIEnv *env, jclass clazz) {
    return lastNightUploadWaitMinutes.load();
    }
extern "C" JNIEXPORT jboolean JNICALL fromjava(getnightscoutuploaderrunning) (JNIEnv *env, jclass clazz) {
    return uploaderrunning.load()?JNI_TRUE:JNI_FALSE;
    }

void enduploaderthread() {
    if(uploaderthreadstarted.load()) {
        uploadercondition.wakebackup(Backup::wakeend);
        }
    }
bool startuploaderthread() {
    bool expected=false;
    if(uploaderthreadstarted.compare_exchange_strong(expected,true)) {
        try {
            std::thread libre(uploaderthread);
            libre.detach();
            }
        catch(...) {
            uploaderthreadstarted=false;
            LOGSTRING("Nightscout uploader thread failed to start\n");
            return false;
            }
        }
    return true;
    }
#endif
