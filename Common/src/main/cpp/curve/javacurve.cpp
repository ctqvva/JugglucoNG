#include "curve.hpp"
#include "fromjava.h"
#include "sensoren.hpp"
#include "share/logs.hpp"
#include <jni.h>
#include <limits>
#include <mutex>
#include <string>
#include <string_view>
#include <sys/prctl.h>
#include <vector>
// #include "curve.hpp"
// #include "nanovg_gl.h"
// #include "nanovg_gl_utils.h"
#include "JCurve.hpp"

extern Sensoren *sensors;
#define NANOVG_GLES2_IMPLEMENTATION

extern "C" JNIEXPORT jint JNICALL fromjava(openglversion)(JNIEnv *env,
                                                          jclass obj) {
#ifdef NANOVG_GLES2_IMPLEMENTATION
  return 2;
#else
  return 3;
#endif
}

/*
*/

extern bool alarmongoing;
extern "C" JNIEXPORT jboolean JNICALL fromjava(getisalarm)(JNIEnv *env,
                                                           jclass obj) {
  return alarmongoing;
}
extern "C" JNIEXPORT void JNICALL fromjava(setisalarm)(JNIEnv *env, jclass obj,
                                                       jboolean val) {
  alarmongoing = val;
}
extern "C" JNIEXPORT jboolean JNICALL fromjava(turnoffalarm)(JNIEnv *env,
                                                             jclass obj) {
  return alarmongoing;
}



extern void setusedsensors();
extern "C" JNIEXPORT void JNICALL fromjava(setmaxsensors)(JNIEnv *env,
                                                          jclass clazz,
                                                          jint nr) {
  setusedsensors();
}

extern uint32_t lastsensorends();
extern "C" JNIEXPORT jlong JNICALL fromjava(sensorends)(JNIEnv *env,
                                                        jclass obj) {
  return lastsensorends();
}

extern "C" JNIEXPORT jstring JNICALL fromjava(getUsedSensorName)(JNIEnv *envin,
                                                                 jclass cl) {
  if (const SensorGlucoseData *sens = sensors->getSensorData();
      sens && sens->pollcount()) {
    const char *name = sens->shortsensorname()->data();
    LOGGER("getUsedSensorName()=%s\n", name);
    return envin->NewStringUTF(name);
  }
  return nullptr;
}

extern int badscanMessage(NVGcontext *avg, int kind);

jobject glucosecurve = 0;

/* glucosecurve is written by the UI thread (onResume/onStop) and read by the
   native worker threads, which call into it from render()/visiblebutton()/
   callshowsensorinfo(). Replacing it without a lock let a worker pass an
   already-deleted global ref to CallVoidMethod and crash the process in
   art::InvokeVirtualOrInterfaceWithVarArgs. Readers take a local ref under the
   lock, so the object stays alive for the duration of the upcall even if the UI
   thread swaps the global out in the meantime. */
static std::mutex glucosecurvemutex;

/* For callers that only need to know whether the UI is attached. */
bool hasglucosecurve() {
  const std::lock_guard<std::mutex> lock(glucosecurvemutex);
  return glucosecurve != nullptr;
}

extern "C" JNIEXPORT void JNICALL fromjava(setpaused)(JNIEnv *env, jclass cl,
                                                      jobject val) {
  jobject old;
  {
    const std::lock_guard<std::mutex> lock(glucosecurvemutex);
    old = glucosecurve;
    glucosecurve = val ? env->NewGlobalRef(val) : nullptr;
  }
  /* Only now that no reader can reach it any more. Readers that got in before
     the swap already hold a local ref that keeps the object alive. */
  if (old)
    env->DeleteGlobalRef(old);
}
#ifndef NOJAVA
JavaVM *vmptr;
static jmethodID summaryready = nullptr;

static jmethodID showsensorinfo = nullptr;
jmethodID jdoglucose = nullptr, jupdateDevices = nullptr,
          jbluetoothEnabled = nullptr, jspeak = nullptr, jresetWearOS = nullptr,
          jbluePermission = nullptr;
static jclass JNIHistorySyncAccess = nullptr;
static jmethodID jhistoryMarkCloneSensor = nullptr,
                 jhistoryReconcilePrimaryCloneSensor = nullptr,
                 jhistoryExportCloneIobSnapshot = nullptr,
                 jhistoryImportCloneIobSnapshot = nullptr,
                 jhistoryExportCloneJournalSnapshot = nullptr,
                 jhistoryImportCloneJournalSnapshot = nullptr,
                 jhistoryExportCloneRecoveryCapabilities = nullptr,
                 jhistoryReceiveCloneRecoveryManifest = nullptr,
                 jhistoryReceiveCloneRecoveryChunk = nullptr,
                 jhistoryExportCloneRecoveryStatus = nullptr,
                 jhistoryReceiveCloneRecoveryCancel = nullptr,
                 jhistoryReceiveCloneRecoveryCommit = nullptr,
                 jhistoryProbeCloneRecoveryOutgoing = nullptr,
                 jhistoryStartCloneRecoveryOutgoing = nullptr,
                 jhistoryNextCloneRecoveryOutgoingAction = nullptr,
                 jhistoryReportCloneRecoveryOutgoingResult = nullptr,
                 jhistoryCloneRecoveryOutgoingStatus = nullptr,
                 jhistoryCancelCloneRecoveryOutgoing = nullptr,
                 jhistoryResumeCloneRecoveryOutgoing = nullptr,
                 jhistorySyncSensor = nullptr,
                 jhistorySyncRecentSensor = nullptr,
                 jhistorySyncSensorWindow = nullptr,
                 jhistoryForceFullSyncSensor = nullptr,
                 jhistoryMergeFullSyncSensor = nullptr;
static jclass JNICalibrationProfileAccess = nullptr;
static jmethodID jexportCalibrationProfile = nullptr,
                 jmirrorProfileSensorIds = nullptr,
                 jimportMirrorCalibrationProfile = nullptr;
// New declarations for MainActivity static methods
jmethodID jopenSettingsPanel = nullptr, jopenSensorListPanel = nullptr,
          jlaunchQrScan = nullptr;
// jmethodID jchangedProfile;
jclass JNIApplic, JNIString, JNIMainActivity, JNINightscoutCalibration;
#ifndef WEAROS
jmethodID jtoGarmin = nullptr, jGarmindeletelast = nullptr,
          jswitchbluetooth = nullptr;
#endif
#ifdef WEAROS
jmethodID jsetinittext = nullptr;
jmethodID jrminitlayout = nullptr;
#endif
extern void initlibreviewjni(JNIEnv *env);
extern void initclarityjni(JNIEnv *env);

extern bool jinitmessages(JNIEnv *env);
#ifndef NOLOG
#include <sys/resource.h>
void showonelimit(const char *name, int resource) {
  struct rlimit rlim;
  if (!getrlimit(resource, &rlim)) {
    LOGGER("getrlimit %-10s cur=%-20lu max=%lu\n", name + 7, rlim.rlim_cur,
           rlim.rlim_max);
  } else {
    flerror("getrlimit(%s..)", name);
  }
}
#define onelimit(x) showonelimit(#x, x)
void showlimits() {
  onelimit(RLIMIT_CPU);
  onelimit(RLIMIT_FSIZE);
  onelimit(RLIMIT_DATA);
  onelimit(RLIMIT_STACK);
  onelimit(RLIMIT_CORE);
  onelimit(RLIMIT_RSS);
  onelimit(RLIMIT_NPROC);
  onelimit(RLIMIT_NOFILE);
  onelimit(RLIMIT_MEMLOCK);
  onelimit(RLIMIT_AS);
  onelimit(RLIMIT_LOCKS);
  onelimit(RLIMIT_SIGPENDING);
  onelimit(RLIMIT_MSGQUEUE);
  onelimit(RLIMIT_NICE);
  onelimit(RLIMIT_RTPRIO);
  onelimit(RLIMIT_RTTIME);
}
#endif

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
  vmptr = vm;
  JNIEnv *env = nullptr;
  LOGAR("JNI_OnLoad");
  /*
  #ifndef NOLOG
     showlimits();
  #endif
  */
  if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
    return JNI_ERR;
  }

  {
    const jclass cl = env->FindClass("tk/glucodata/GlucoseCurve");
    if (!cl) {
      summaryready = nullptr;
      LOGAR("Can't find GlucoseCurve");
    } else {
      LOGAR("found GlucoseCurve");
      summaryready = env->GetMethodID(cl, "summaryready", "()V");
      showsensorinfo =
          env->GetMethodID(cl, "showsensorinfo", "(Ljava/lang/String;J)V");
      env->DeleteLocalRef(cl);
    }
  }

  {
    const static jclass cl = env->FindClass("java/lang/String");
    if (cl) {
      JNIString = (jclass)env->NewGlobalRef(cl);
      env->DeleteLocalRef(cl);
    }
  }
  {
    const static jclass cl = env->FindClass("tk/glucodata/Applic");
    if (cl) {
      JNIApplic = (jclass)env->NewGlobalRef(cl);
      env->DeleteLocalRef(cl);
      if (!(jdoglucose = env->GetStaticMethodID(
                JNIApplic, "doglucose", "(Ljava/lang/String;IFFIJZJJI)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIApplic,"doglucose","(Ljava/lang/String;IFFIJZJJI)V"))) failed)"
            "");
      }
      if (!(jupdateDevices =
                env->GetStaticMethodID(JNIApplic, "updateDevices", "()Z"))) {
        LOGAR(
            R"(jupdateDevices=env->GetStaticMethodID(JNIApplic,"updateDevices","()Z") failed)"
            "");
      }
      if (!(jbluetoothEnabled =
                env->GetStaticMethodID(JNIApplic, "bluetoothEnabled", "()Z"))) {
        LOGAR(
            R"(jbluetoothEnabled=env->GetStaticMethodID(JNIApplic,"bluetoothEnabled","()Z") failed)"
            "");
      }
      if (!(jspeak = env->GetStaticMethodID(JNIApplic, "speak",
                                            "(Ljava/lang/String;)V"))) {
        LOGAR(
            R"(jspeak=env->GetStaticMethodID(JNIApplic,"speak","(Ljava/lang/String;)V") failed)"
            "");
      }
      if (!(jresetWearOS =
                env->GetStaticMethodID(JNIApplic, "resetWearOS", "()V"))) {
        LOGAR(
            R"(jresetWearOS=env->GetStaticMethodID(JNIApplic,"resetWearOS","()V") failed)"
            "");
      }
      /*  if(!(jchangedProfile=env->GetStaticMethodID(JNIApplic,"changedProfile","()V")))
         {
           LOGAR(R"(jchangedProfile=env->GetStaticMethodID(JNIApplic,"changedProfile","()V")
         failed)" "");
           } */
#ifdef WEAROS
      if (!(jsetinittext = env->GetStaticMethodID(JNIApplic, "setinittext",
                                                  "(Ljava/lang/String;)V"))) {
        LOGAR(
            R"%(jsetinittext=env->GetStaticMethodID(JNIApplic,"setinittext","(Ljava/lang/String;)V)" failed)%");
      }
      if (!(jrminitlayout =
                env->GetStaticMethodID(JNIApplic, "rminitlayout", "()V"))) {
        LOGAR(
            R"%(jrminitlayout=env->GetStaticMethodID(JNIApplic,"rminitlayout","()V)" failed)%");
      }
#else
      if (!(jtoGarmin =
                env->GetStaticMethodID(JNIApplic, "toGarmin", "(I)V"))) {
        LOGAR(
            R"(jtoGarmin=env->GetStaticMethodID(JNIApplic,"toGarmin","(I)V") failed)"
            "");
      }
      if (!(jGarmindeletelast = env->GetStaticMethodID(
                JNIApplic, "Garmindeletelast", "(III)V"))) {
        LOGAR(
            R"(jGarmindeletelast=env->GetStaticMethodID(JNIApplic,"Garmindeletelast","(III)V") failed)"
            "");
      }
      if (!(jswitchbluetooth = env->GetStaticMethodID(
                JNIApplic, "switchbluetooth", "(Ljava/lang/String;[BZ)Z"))) {
        LOGAR(
            R"(jswitchbluetooth=env->GetStaticMethodID(JNIApplic,"switchbluetooth","(Ljava/lang/String;[BZ)Z") failed)"
            "");
      }
#endif
      if (!(jbluePermission =
                env->GetStaticMethodID(JNIApplic, "bluePermission", "()I"))) {
        LOGAR(R"(GetStaticMethodID(JNIApplic,"bluePermission","()I") failed)"
              "");
      }
      /*
   if(!(jtoCalendar=env->GetStaticMethodID(JNIApplic,"toCalendar","()V"))) {
      LOGAR(R"(jtoCalendar=env->GetStaticMethodID(JNIApplic,"toCalendar","(Ljava/lang/String;)V")
   failed)" "");
      } */
    } else {
      LOGAR(R"(FindClass("tk/glucodata/Applic") failed)"
            "");
    }
  }

  {
    const static jclass cl = env->FindClass("tk/glucodata/HistorySyncAccess");
    if (cl) {
      JNIHistorySyncAccess = (jclass)env->NewGlobalRef(cl);
      env->DeleteLocalRef(cl);
      if (!(jhistoryMarkCloneSensor = env->GetStaticMethodID(
                JNIHistorySyncAccess, "markCloneSensor",
                "(Ljava/lang/String;ILjava/lang/String;)Z"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"markCloneSensor","(Ljava/lang/String;ILjava/lang/String;)Z") failed)"
            "");
      }
      if (!(jhistoryReconcilePrimaryCloneSensor = env->GetStaticMethodID(
                JNIHistorySyncAccess, "reconcilePrimaryCloneSensor",
                "(Ljava/lang/String;)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"reconcilePrimaryCloneSensor","(Ljava/lang/String;)V") failed)"
            "");
      }
      if (!(jhistoryExportCloneIobSnapshot = env->GetStaticMethodID(
                JNIHistorySyncAccess, "exportCloneIobSnapshot",
                "()Ljava/lang/String;"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"exportCloneIobSnapshot","()Ljava/lang/String;") failed)"
            "");
      }
      if (!(jhistoryImportCloneIobSnapshot = env->GetStaticMethodID(
                JNIHistorySyncAccess, "importCloneIobSnapshot",
                "(Ljava/lang/String;)Z"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"importCloneIobSnapshot","(Ljava/lang/String;)Z") failed)"
            "");
      }
      if (!(jhistoryExportCloneJournalSnapshot = env->GetStaticMethodID(
                JNIHistorySyncAccess, "exportCloneJournalSnapshot",
                "()Ljava/lang/String;"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"exportCloneJournalSnapshot","()Ljava/lang/String;") failed)"
            "");
      }
      if (!(jhistoryImportCloneJournalSnapshot = env->GetStaticMethodID(
                JNIHistorySyncAccess, "importCloneJournalSnapshot",
                "(Ljava/lang/String;I)Z"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"importCloneJournalSnapshot","(Ljava/lang/String;I)Z") failed)"
            "");
      }
      if (!(jhistoryExportCloneRecoveryCapabilities = env->GetStaticMethodID(
                JNIHistorySyncAccess, "exportCloneRecoveryCapabilities", "()[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"exportCloneRecoveryCapabilities","()[B") failed)"
            "");
      }
      if (!(jhistoryReceiveCloneRecoveryManifest = env->GetStaticMethodID(
                JNIHistorySyncAccess, "receiveCloneRecoveryManifest", "([B)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"receiveCloneRecoveryManifest","([B)[B") failed)"
            "");
      }
      if (!(jhistoryReceiveCloneRecoveryChunk = env->GetStaticMethodID(
                JNIHistorySyncAccess, "receiveCloneRecoveryChunk",
                "(Ljava/lang/String;J[B)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"receiveCloneRecoveryChunk","(Ljava/lang/String;J[B)[B") failed)"
            "");
      }
      if (!(jhistoryExportCloneRecoveryStatus = env->GetStaticMethodID(
                JNIHistorySyncAccess, "exportCloneRecoveryStatus",
                "(Ljava/lang/String;)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"exportCloneRecoveryStatus","(Ljava/lang/String;)[B") failed)"
            "");
      }
      if (!(jhistoryReceiveCloneRecoveryCancel = env->GetStaticMethodID(
                JNIHistorySyncAccess, "receiveCloneRecoveryCancel", "([B)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"receiveCloneRecoveryCancel","([B)[B") failed)"
            "");
      }
      if (!(jhistoryReceiveCloneRecoveryCommit = env->GetStaticMethodID(
                JNIHistorySyncAccess, "receiveCloneRecoveryCommit", "([BI)Z"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"receiveCloneRecoveryCommit","([BI)Z") failed)"
            "");
      }
      if (!(jhistoryProbeCloneRecoveryOutgoing = env->GetStaticMethodID(
                JNIHistorySyncAccess, "probeCloneRecoveryOutgoing",
                "(Ljava/lang/String;J)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"probeCloneRecoveryOutgoing","(Ljava/lang/String;J)[B") failed)"
            "");
      }
      if (!(jhistoryStartCloneRecoveryOutgoing = env->GetStaticMethodID(
                JNIHistorySyncAccess, "startCloneRecoveryOutgoing",
                "(Ljava/lang/String;JLjava/lang/String;ZZ)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"startCloneRecoveryOutgoing","(Ljava/lang/String;JLjava/lang/String;ZZ)[B") failed)"
            "");
      }
      if (!(jhistoryNextCloneRecoveryOutgoingAction = env->GetStaticMethodID(
                JNIHistorySyncAccess, "nextCloneRecoveryOutgoingAction",
                "(Ljava/lang/String;J)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"nextCloneRecoveryOutgoingAction","(Ljava/lang/String;J)[B") failed)"
            "");
      }
      if (!(jhistoryReportCloneRecoveryOutgoingResult = env->GetStaticMethodID(
                JNIHistorySyncAccess, "reportCloneRecoveryOutgoingResult",
                "(Ljava/lang/String;J[B)I"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"reportCloneRecoveryOutgoingResult","(Ljava/lang/String;J[B)I") failed)"
            "");
      }
      if (!(jhistoryCloneRecoveryOutgoingStatus = env->GetStaticMethodID(
                JNIHistorySyncAccess, "cloneRecoveryOutgoingStatus",
                "(Ljava/lang/String;)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"cloneRecoveryOutgoingStatus","(Ljava/lang/String;)[B") failed)"
            "");
      }
      if (!(jhistoryCancelCloneRecoveryOutgoing = env->GetStaticMethodID(
                JNIHistorySyncAccess, "cancelCloneRecoveryOutgoing",
                "(Ljava/lang/String;)[B"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"cancelCloneRecoveryOutgoing","(Ljava/lang/String;)[B") failed)"
            "");
      }
      if (!(jhistoryResumeCloneRecoveryOutgoing = env->GetStaticMethodID(
                JNIHistorySyncAccess, "resumeCloneRecoveryOutgoing",
                "(Ljava/lang/String;J)I"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"resumeCloneRecoveryOutgoing","(Ljava/lang/String;J)I") failed)"
            "");
      }
      if (!(jhistorySyncSensor = env->GetStaticMethodID(
                JNIHistorySyncAccess, "syncSensorFromNative",
                "(Ljava/lang/String;Z)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"syncSensorFromNative","(Ljava/lang/String;Z)V") failed)"
            "");
      }
      if (!(jhistorySyncRecentSensor = env->GetStaticMethodID(
                JNIHistorySyncAccess, "syncRecentSensorFromNative",
                "(Ljava/lang/String;J)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"syncRecentSensorFromNative","(Ljava/lang/String;J)V") failed)"
            "");
      }
      if (!(jhistorySyncSensorWindow = env->GetStaticMethodID(
                JNIHistorySyncAccess, "syncSensorWindowFromNative",
                "(Ljava/lang/String;J)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"syncSensorWindowFromNative","(Ljava/lang/String;J)V") failed)"
            "");
      }
      if (!(jhistoryForceFullSyncSensor = env->GetStaticMethodID(
                JNIHistorySyncAccess, "forceFullSyncForSensor",
                "(Ljava/lang/String;)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"forceFullSyncForSensor","(Ljava/lang/String;)V") failed)"
            "");
      }
      if (!(jhistoryMergeFullSyncSensor = env->GetStaticMethodID(
                JNIHistorySyncAccess, "mergeFullSyncForSensor",
                "(Ljava/lang/String;)V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIHistorySyncAccess,"mergeFullSyncForSensor","(Ljava/lang/String;)V") failed)"
            "");
      }
    } else {
      LOGAR(R"(FindClass("tk/glucodata/HistorySyncAccess") failed)"
            "");
      env->ExceptionClear();
    }
  }

  {
    const static jclass cl = env->FindClass("tk/glucodata/CalibrationProfileAccess");
    if (cl) {
      JNICalibrationProfileAccess = (jclass)env->NewGlobalRef(cl);
      env->DeleteLocalRef(cl);
      if (!(jmirrorProfileSensorIds = env->GetStaticMethodID(
          JNICalibrationProfileAccess, "mirrorProfileSensorIds",
          "()[Ljava/lang/String;"))) {
        LOGAR("GetStaticMethodID mirrorProfileSensorIds failed");
        env->ExceptionClear();
      }
      if (!(jexportCalibrationProfile = env->GetStaticMethodID(
                JNICalibrationProfileAccess, "exportProfileForSensorAsJson",
                "(Ljava/lang/String;)Ljava/lang/String;"))) {
        LOGAR(
            R"(GetStaticMethodID(JNICalibrationProfileAccess,"exportProfileForSensorAsJson","(Ljava/lang/String;)Ljava/lang/String;") failed)"
            "");
      }
      if (!(jimportMirrorCalibrationProfile = env->GetStaticMethodID(
                JNICalibrationProfileAccess, "importMirrorProfileFromJson",
                "(Ljava/lang/String;Ljava/lang/String;)Z"))) {
        LOGAR(
            R"(GetStaticMethodID(JNICalibrationProfileAccess,"importMirrorProfileFromJson","(Ljava/lang/String;Ljava/lang/String;)Z") failed)"
            "");
      }
    } else {
      LOGAR(R"(FindClass("tk/glucodata/CalibrationProfileAccess") failed)");
      env->ExceptionClear();
    }
  }

  {
    const static jclass cl = env->FindClass("tk/glucodata/NightscoutCalibration");
    if (cl) {
      JNINightscoutCalibration = (jclass)env->NewGlobalRef(cl);
      env->DeleteLocalRef(cl);
    } else {
      LOGAR(R"(FindClass("tk/glucodata/NightscoutCalibration") failed)");
      env->ExceptionClear();
    }
  }

  {
    const static jclass cl = env->FindClass("tk/glucodata/MainActivity");
    if (cl) {
      JNIMainActivity = (jclass)env->NewGlobalRef(cl);
      env->DeleteLocalRef(cl);
      if (!(jopenSettingsPanel = env->GetStaticMethodID(
                JNIMainActivity, "openSettingsPanel", "()V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIMainActivity,"openSettingsPanel","()V") failed)"
            "");
      }
      if (!(jopenSensorListPanel = env->GetStaticMethodID(
                JNIMainActivity, "openSensorListPanel", "()V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIMainActivity,"openSensorListPanel","()V") failed)"
            "");
      }
      if (!(jlaunchQrScan = env->GetStaticMethodID(JNIMainActivity,
                                                   "launchQrScan", "()V"))) {
        LOGAR(
            R"(GetStaticMethodID(JNIMainActivity,"launchQrScan","()V") failed)"
            "");
      }
    } else {
      LOGAR(R"(FindClass("tk/glucodata/MainActivity") failed)"
            "");
    }
  }

  /*
const static jclass clappl=env->FindClass("tk/glucodata/Applic");
jclass Applic=nullptr;
jmethodID jupdatescreen=nullptr;
if(clappl) {
  Applic= (jclass)env->NewGlobalRef(clappl);
  env->DeleteLocalRef(clappl);
  jupdatescreen=env->GetStaticMethodID(Applic,"updatescreen","()V");
  }
bool loadglucoseclass(JNIEnv *env);
if(loadglucoseclass(env)) {
  LOGSTRING("end JNI_OnLoad\n");
   return JNI_VERSION_1_6;
   }
return JNI_ERR;
*/
#ifndef WEAROS
  initlibreviewjni(env);
  initclarityjni(env);
#endif

#ifdef WEAROS_MESSAGES
  jinitmessages(env);
#endif

  LOGAR("end JNI_OnLoad");
  return JNI_VERSION_1_6;
}
class attach {
  JNIEnv *env;

public:
  attach() {
    char buf[17];
    prctl(PR_GET_NAME, buf, 0, 0, 0);
    vmptr->AttachCurrentThreadAsDaemon(&env, nullptr);
    prctl(PR_SET_NAME, buf, 0, 0, 0);
  }
  ~attach() { vmptr->DetachCurrentThread(); }
  [[nodiscard]] JNIEnv *get() const { return env; }
};

JNIEnv *getenv() {
  const thread_local static attach env;
  return env.get();
}
bool bluetoothEnabled() {
  return getenv()->CallStaticBooleanMethod(JNIApplic, jbluetoothEnabled);
}
int bluePermission() {
  return getenv()->CallStaticIntMethod(JNIApplic, jbluePermission);
}
void javaMirrorSyncSensor(const char *serial, bool forceFull, int cloneTransport,
                          const char *cloneConnectionIdentity) {
  if (!serial || !*serial) {
    return;
  }
  if (!JNIHistorySyncAccess) {
    LOGAR("JNIHistorySyncAccess==null");
    return;
  }
  JNIEnv *env = getenv();
  jstring jserial = env->NewStringUTF(serial);
  jstring jconnectionIdentity = env->NewStringUTF(
      cloneConnectionIdentity ? cloneConnectionIdentity : "");
  bool accepted = false;
  if (jhistoryMarkCloneSensor) {
    accepted = env->CallStaticBooleanMethod(
        JNIHistorySyncAccess, jhistoryMarkCloneSensor,
        jserial, cloneTransport, jconnectionIdentity);
    if (env->ExceptionCheck()) {
      LOGAR("markCloneSensor exception");
      env->ExceptionClear();
      accepted = false;
    }
  }
  if (!accepted) {
    env->DeleteLocalRef(jconnectionIdentity);
    env->DeleteLocalRef(jserial);
    LOGAR("Clone sensor sync rejected while local reception is disabled");
    return;
  }
  if (forceFull) {
    if (jhistoryMergeFullSyncSensor) {
      env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistoryMergeFullSyncSensor,
                                jserial);
    } else if (jhistoryForceFullSyncSensor) {
      env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistoryForceFullSyncSensor,
                                jserial);
    } else if (jhistorySyncSensor) {
      env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistorySyncSensor, jserial,
                                JNI_TRUE);
    } else {
      LOGAR("mirror full sync methods unavailable");
    }
  } else {
    if (!jhistorySyncSensor) {
      LOGAR("jhistorySyncSensor==null");
    } else {
      env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistorySyncSensor, jserial,
                                JNI_FALSE);
    }
  }
  env->DeleteLocalRef(jconnectionIdentity);
  env->DeleteLocalRef(jserial);
  if (env->ExceptionCheck()) {
    LOGAR("javaMirrorSyncSensor exception");
    env->ExceptionClear();
  }
}

void javaMirrorSyncRecentSensor(const char *serial, int64_t anchorTimeMs,
                                int cloneTransport, const char *cloneConnectionIdentity) {
  if (!serial || !*serial || anchorTimeMs <= 0 || !JNIHistorySyncAccess) {
    return;
  }
  JNIEnv *env = getenv();
  jstring jserial = env->NewStringUTF(serial);
  jstring jconnectionIdentity = env->NewStringUTF(
      cloneConnectionIdentity ? cloneConnectionIdentity : "");
  bool accepted = false;
  if (jhistoryMarkCloneSensor) {
    accepted = env->CallStaticBooleanMethod(
        JNIHistorySyncAccess, jhistoryMarkCloneSensor,
        jserial, cloneTransport, jconnectionIdentity);
    if (env->ExceptionCheck()) {
      LOGAR("markCloneSensor exception");
      env->ExceptionClear();
      accepted = false;
    }
  }
  if (!accepted) {
    env->DeleteLocalRef(jconnectionIdentity);
    env->DeleteLocalRef(jserial);
    LOGAR("Clone recent sensor sync rejected while local reception is disabled");
    return;
  }
  if (jhistorySyncRecentSensor) {
    env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistorySyncRecentSensor,
                              jserial, static_cast<jlong>(anchorTimeMs));
  }
  env->DeleteLocalRef(jconnectionIdentity);
  env->DeleteLocalRef(jserial);
  if (env->ExceptionCheck()) {
    LOGAR("javaMirrorSyncRecentSensor exception");
    env->ExceptionClear();
  }
}

void javaMirrorSyncSensorWindow(const char *serial, int64_t startTimeMs,
                                int cloneTransport, const char *cloneConnectionIdentity) {
  if (!serial || !*serial || startTimeMs < 0 || !JNIHistorySyncAccess) {
    return;
  }
  JNIEnv *env = getenv();
  jstring jserial = env->NewStringUTF(serial);
  jstring jconnectionIdentity = env->NewStringUTF(
      cloneConnectionIdentity ? cloneConnectionIdentity : "");
  bool accepted = false;
  if (jhistoryMarkCloneSensor) {
    accepted = env->CallStaticBooleanMethod(
        JNIHistorySyncAccess, jhistoryMarkCloneSensor,
        jserial, cloneTransport, jconnectionIdentity);
    if (env->ExceptionCheck()) {
      LOGAR("markCloneSensor exception");
      env->ExceptionClear();
      accepted = false;
    }
  }
  if (!accepted) {
    env->DeleteLocalRef(jconnectionIdentity);
    env->DeleteLocalRef(jserial);
    LOGAR("Clone sensor window sync rejected while local reception is disabled");
    return;
  }
  if (jhistorySyncSensorWindow) {
    env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistorySyncSensorWindow,
                              jserial, static_cast<jlong>(startTimeMs));
  } else if (jhistorySyncSensor) {
    env->CallStaticVoidMethod(JNIHistorySyncAccess, jhistorySyncSensor,
                              jserial, JNI_FALSE);
  }
  env->DeleteLocalRef(jconnectionIdentity);
  env->DeleteLocalRef(jserial);
  if (env->ExceptionCheck()) {
    LOGAR("javaMirrorSyncSensorWindow exception");
    env->ExceptionClear();
  }
}

void javaMirrorReconcilePrimarySensor(const char *serial) {
  if (!JNIHistorySyncAccess || !jhistoryReconcilePrimaryCloneSensor)
    return;
  JNIEnv *env = getenv();
  jstring jserial = serial ? env->NewStringUTF(serial) : nullptr;
  env->CallStaticVoidMethod(JNIHistorySyncAccess,
                            jhistoryReconcilePrimaryCloneSensor, jserial);
  if (jserial)
    env->DeleteLocalRef(jserial);
  if (env->ExceptionCheck()) {
    LOGAR("javaMirrorReconcilePrimarySensor exception");
    env->ExceptionDescribe();
    env->ExceptionClear();
  }
}

std::string javaExportCloneIobSnapshot() {
  if (!JNIHistorySyncAccess || !jhistoryExportCloneIobSnapshot) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jjson = (jstring)env->CallStaticObjectMethod(
      JNIHistorySyncAccess, jhistoryExportCloneIobSnapshot);
  if (env->ExceptionCheck()) {
    LOGAR("javaExportCloneIobSnapshot exception");
    env->ExceptionClear();
    return {};
  }
  if (!jjson) {
    return {};
  }
  const char *chars = env->GetStringUTFChars(jjson, nullptr);
  std::string out = chars ? std::string(chars) : std::string();
  if (chars) {
    env->ReleaseStringUTFChars(jjson, chars);
  }
  env->DeleteLocalRef(jjson);
  return out;
}

void javaImportCloneIobSnapshot(const char *json) {
  if (!json || !*json || !JNIHistorySyncAccess || !jhistoryImportCloneIobSnapshot) {
    return;
  }
  JNIEnv *env = getenv();
  jstring jjson = env->NewStringUTF(json);
  env->CallStaticBooleanMethod(JNIHistorySyncAccess,
                               jhistoryImportCloneIobSnapshot, jjson);
  env->DeleteLocalRef(jjson);
  if (env->ExceptionCheck()) {
    LOGAR("javaImportCloneIobSnapshot exception");
    env->ExceptionClear();
  }
}

std::string javaExportCloneJournalSnapshot() {
  if (!JNIHistorySyncAccess || !jhistoryExportCloneJournalSnapshot) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jjson = (jstring)env->CallStaticObjectMethod(
      JNIHistorySyncAccess, jhistoryExportCloneJournalSnapshot);
  if (env->ExceptionCheck()) {
    LOGAR("javaExportCloneJournalSnapshot exception");
    env->ExceptionClear();
    return {};
  }
  if (!jjson) {
    return {};
  }
  const char *chars = env->GetStringUTFChars(jjson, nullptr);
  std::string out = chars ? std::string(chars) : std::string();
  if (chars) {
    env->ReleaseStringUTFChars(jjson, chars);
  }
  env->DeleteLocalRef(jjson);
  return out;
}

void javaImportCloneJournalSnapshot(const char *json, int transportCode) {
  if (!json || !*json || !JNIHistorySyncAccess ||
      !jhistoryImportCloneJournalSnapshot) {
    return;
  }
  JNIEnv *env = getenv();
  jstring jjson = env->NewStringUTF(json);
  env->CallStaticBooleanMethod(JNIHistorySyncAccess,
                               jhistoryImportCloneJournalSnapshot, jjson,
                               static_cast<jint>(transportCode));
  env->DeleteLocalRef(jjson);
  if (env->ExceptionCheck()) {
    LOGAR("javaImportCloneJournalSnapshot exception");
    env->ExceptionClear();
  }
}

bool javaCloneRecoveryBridgeReady() {
  return JNIHistorySyncAccess && jhistoryExportCloneRecoveryCapabilities &&
         jhistoryReceiveCloneRecoveryManifest &&
         jhistoryReceiveCloneRecoveryChunk &&
         jhistoryExportCloneRecoveryStatus &&
         jhistoryReceiveCloneRecoveryCancel &&
         jhistoryReceiveCloneRecoveryCommit;
}

bool javaCloneRecoverySenderBridgeReady() {
  return JNIHistorySyncAccess && jhistoryProbeCloneRecoveryOutgoing &&
         jhistoryStartCloneRecoveryOutgoing &&
         jhistoryNextCloneRecoveryOutgoingAction &&
         jhistoryReportCloneRecoveryOutgoingResult &&
         jhistoryCloneRecoveryOutgoingStatus &&
         jhistoryCancelCloneRecoveryOutgoing &&
         jhistoryResumeCloneRecoveryOutgoing;
}

static jbyteArray newCloneRecoveryByteArray(JNIEnv *env, const uint8_t *bytes,
                                            size_t size) {
  if (!bytes || size == 0 ||
      size > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
    return nullptr;
  }
  jbyteArray result = env->NewByteArray(static_cast<jsize>(size));
  if (result) {
    env->SetByteArrayRegion(result, 0, static_cast<jsize>(size),
                            reinterpret_cast<const jbyte *>(bytes));
  }
  return result;
}

static std::vector<uint8_t> takeCloneRecoveryByteArray(JNIEnv *env,
                                                       jbyteArray value) {
  if (!value) {
    return {};
  }
  const jsize size = env->GetArrayLength(value);
  std::vector<uint8_t> result(size > 0 ? static_cast<size_t>(size) : 0U);
  if (size > 0) {
    env->GetByteArrayRegion(value, 0, size,
                            reinterpret_cast<jbyte *>(result.data()));
  }
  env->DeleteLocalRef(value);
  if (env->ExceptionCheck()) {
    LOGAR("Clone recovery byte-array bridge exception");
    env->ExceptionClear();
    return {};
  }
  return result;
}

static std::vector<uint8_t> callCloneRecoveryOutgoingLabelGeneration(
    jmethodID method, const char *iceLabel, int64_t connectionGeneration) {
  if (!method || !iceLabel || !*iceLabel || connectionGeneration < 0 ||
      !javaCloneRecoverySenderBridgeReady()) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jlabel = env->NewStringUTF(iceLabel);
  if (!jlabel || env->ExceptionCheck()) {
    env->ExceptionClear();
    return {};
  }
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(
      JNIHistorySyncAccess, method, jlabel,
      static_cast<jlong>(connectionGeneration)));
  env->DeleteLocalRef(jlabel);
  if (env->ExceptionCheck()) {
    LOGAR("Clone recovery outgoing label/generation bridge exception");
    env->ExceptionClear();
    return {};
  }
  return takeCloneRecoveryByteArray(env, result);
}

std::vector<uint8_t>
javaProbeCloneRecoveryOutgoing(const char *iceLabel,
                               int64_t connectionGeneration) {
  return callCloneRecoveryOutgoingLabelGeneration(
      jhistoryProbeCloneRecoveryOutgoing, iceLabel, connectionGeneration);
}

std::vector<uint8_t>
javaNextCloneRecoveryOutgoingAction(const char *iceLabel,
                                    int64_t connectionGeneration) {
  return callCloneRecoveryOutgoingLabelGeneration(
      jhistoryNextCloneRecoveryOutgoingAction, iceLabel, connectionGeneration);
}

std::vector<uint8_t> javaStartCloneRecoveryOutgoing(
    const char *iceLabel, int64_t connectionGeneration, const char *modeWire,
    bool includeJournal, bool recoverFromReceiver) {
  if (!iceLabel || !*iceLabel || !modeWire || !*modeWire ||
      connectionGeneration < 0 || !javaCloneRecoverySenderBridgeReady()) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jlabel = env->NewStringUTF(iceLabel);
  jstring jmode = env->NewStringUTF(modeWire);
  if (!jlabel || !jmode || env->ExceptionCheck()) {
    if (jlabel) env->DeleteLocalRef(jlabel);
    if (jmode) env->DeleteLocalRef(jmode);
    env->ExceptionClear();
    return {};
  }
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(
      JNIHistorySyncAccess, jhistoryStartCloneRecoveryOutgoing, jlabel,
      static_cast<jlong>(connectionGeneration), jmode,
      static_cast<jboolean>(includeJournal), static_cast<jboolean>(recoverFromReceiver)));
  env->DeleteLocalRef(jmode);
  env->DeleteLocalRef(jlabel);
  if (env->ExceptionCheck()) {
    LOGAR("javaStartCloneRecoveryOutgoing exception");
    env->ExceptionClear();
    return {};
  }
  return takeCloneRecoveryByteArray(env, result);
}

int javaReportCloneRecoveryOutgoingResult(
    const char *iceLabel, int64_t connectionGeneration, const uint8_t *result,
    size_t resultSize) {
  if (!iceLabel || !*iceLabel || connectionGeneration < 0 || !result ||
      resultSize == 0 || !javaCloneRecoverySenderBridgeReady()) {
    return 0;
  }
  JNIEnv *env = getenv();
  jstring jlabel = env->NewStringUTF(iceLabel);
  jbyteArray jresult = newCloneRecoveryByteArray(env, result, resultSize);
  if (!jlabel || !jresult || env->ExceptionCheck()) {
    if (jlabel) env->DeleteLocalRef(jlabel);
    if (jresult) env->DeleteLocalRef(jresult);
    env->ExceptionClear();
    return 0;
  }
  const jint directive = env->CallStaticIntMethod(
      JNIHistorySyncAccess, jhistoryReportCloneRecoveryOutgoingResult, jlabel,
      static_cast<jlong>(connectionGeneration), jresult);
  env->DeleteLocalRef(jresult);
  env->DeleteLocalRef(jlabel);
  if (env->ExceptionCheck()) {
    LOGAR("javaReportCloneRecoveryOutgoingResult exception");
    env->ExceptionClear();
    return 0;
  }
  return directive == 1 ? 1 : 0;
}

static std::vector<uint8_t>
callCloneRecoveryOutgoingLabel(jmethodID method, const char *iceLabel) {
  if (!method || !iceLabel || !*iceLabel ||
      !javaCloneRecoverySenderBridgeReady()) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jlabel = env->NewStringUTF(iceLabel);
  if (!jlabel || env->ExceptionCheck()) {
    env->ExceptionClear();
    return {};
  }
  jbyteArray result = static_cast<jbyteArray>(
      env->CallStaticObjectMethod(JNIHistorySyncAccess, method, jlabel));
  env->DeleteLocalRef(jlabel);
  if (env->ExceptionCheck()) {
    LOGAR("Clone recovery outgoing label bridge exception");
    env->ExceptionClear();
    return {};
  }
  return takeCloneRecoveryByteArray(env, result);
}

std::vector<uint8_t> javaCloneRecoveryOutgoingStatus(const char *iceLabel) {
  return callCloneRecoveryOutgoingLabel(jhistoryCloneRecoveryOutgoingStatus,
                                        iceLabel);
}

std::vector<uint8_t> javaCancelCloneRecoveryOutgoing(const char *iceLabel) {
  return callCloneRecoveryOutgoingLabel(jhistoryCancelCloneRecoveryOutgoing,
                                        iceLabel);
}

int javaResumeCloneRecoveryOutgoing(const char *iceLabel,
                                    int64_t connectionGeneration) {
  if (!iceLabel || !*iceLabel || connectionGeneration < 0 ||
      !javaCloneRecoverySenderBridgeReady()) {
    return -1;
  }
  JNIEnv *env = getenv();
  jstring jlabel = env->NewStringUTF(iceLabel);
  if (!jlabel || env->ExceptionCheck()) {
    env->ExceptionClear();
    return -1;
  }
  const jint directive = env->CallStaticIntMethod(
      JNIHistorySyncAccess, jhistoryResumeCloneRecoveryOutgoing, jlabel,
      static_cast<jlong>(connectionGeneration));
  env->DeleteLocalRef(jlabel);
  if (env->ExceptionCheck()) {
    LOGAR("javaResumeCloneRecoveryOutgoing exception");
    env->ExceptionClear();
    return -1;
  }
  return directive == 0 || directive == 1 ? directive : -1;
}

std::vector<uint8_t> javaExportCloneRecoveryCapabilities() {
  if (!javaCloneRecoveryBridgeReady()) {
    return {};
  }
  JNIEnv *env = getenv();
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(
      JNIHistorySyncAccess, jhistoryExportCloneRecoveryCapabilities));
  if (env->ExceptionCheck()) {
    LOGAR("javaExportCloneRecoveryCapabilities exception");
    env->ExceptionClear();
    return {};
  }
  return takeCloneRecoveryByteArray(env, result);
}

std::vector<uint8_t> javaExportCloneRecoveryStatus(const char *jobId) {
  if (!jobId || !*jobId || !javaCloneRecoveryBridgeReady()) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jjobId = env->NewStringUTF(jobId);
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(
      JNIHistorySyncAccess, jhistoryExportCloneRecoveryStatus, jjobId));
  env->DeleteLocalRef(jjobId);
  if (env->ExceptionCheck()) {
    LOGAR("javaExportCloneRecoveryStatus exception");
    env->ExceptionClear();
    return {};
  }
  return takeCloneRecoveryByteArray(env, result);
}

static bool callCloneRecoveryControl(JNIEnv *env, jmethodID method,
                                     const uint8_t *bytes, size_t size) {
  if (!method || !bytes || size == 0 || !javaCloneRecoveryBridgeReady()) {
    return false;
  }
  jbyteArray input = newCloneRecoveryByteArray(env, bytes, size);
  if (!input || env->ExceptionCheck()) {
    env->ExceptionClear();
    return false;
  }
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(
      JNIHistorySyncAccess, method, input));
  env->DeleteLocalRef(input);
  if (env->ExceptionCheck()) {
    LOGAR("Clone recovery control bridge exception");
    env->ExceptionClear();
    return false;
  }
  const bool accepted = result && env->GetArrayLength(result) > 0;
  if (result) {
    env->DeleteLocalRef(result);
  }
  return accepted;
}

bool javaReceiveCloneRecoveryRequest(const uint8_t *bytes, size_t size) {
  if (!javaCloneRecoveryBridgeReady()) return false;
  JNIEnv *env = getenv();
  jmethodID method = env->GetStaticMethodID(JNIHistorySyncAccess, "receiveCloneRecoveryRequest", "([B)Z");
  if (!method || env->ExceptionCheck()) { env->ExceptionClear(); return false; }
  jbyteArray input = newCloneRecoveryByteArray(env, bytes, size);
  if (!input) return false;
  const jboolean result = env->CallStaticBooleanMethod(JNIHistorySyncAccess, method, input);
  env->DeleteLocalRef(input);
  if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
  return result == JNI_TRUE;
}

bool javaReadCloneRecoveryPullFile(const char *jobId, bool packageChunk, int64_t offset,
                                   int maximumBytes, std::vector<uint8_t> &out) {
  if (!jobId || !javaCloneRecoveryBridgeReady()) return false;
  JNIEnv *env = getenv();
  jmethodID method = env->GetStaticMethodID(JNIHistorySyncAccess, "readCloneRecoveryPullFile", "(Ljava/lang/String;ZJI)[B");
  if (!method || env->ExceptionCheck()) { env->ExceptionClear(); return false; }
  jstring label = env->NewStringUTF(jobId);
  if (!label) { if (env->ExceptionCheck()) env->ExceptionClear(); return false; }
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(JNIHistorySyncAccess,
      method, label, static_cast<jboolean>(packageChunk), static_cast<jlong>(offset),
      static_cast<jint>(maximumBytes)));
  env->DeleteLocalRef(label);
  if (env->ExceptionCheck()) { env->ExceptionClear(); if (result) env->DeleteLocalRef(result); return false; }
  if (!result) return false;
  out = takeCloneRecoveryByteArray(env, result);
  return out.size() <= static_cast<size_t>(maximumBytes);
}

bool javaReceiveCloneRecoveryManifest(const uint8_t *bytes, size_t size) {
  return callCloneRecoveryControl(getenv(), jhistoryReceiveCloneRecoveryManifest,
                                  bytes, size);
}

bool javaReceiveCloneRecoveryChunk(const char *jobId, int64_t offset,
                                   const uint8_t *bytes, size_t size) {
  if (!jobId || !*jobId || offset < 0 || !bytes || size == 0 ||
      !javaCloneRecoveryBridgeReady()) {
    return false;
  }
  JNIEnv *env = getenv();
  jstring jjobId = env->NewStringUTF(jobId);
  jbyteArray input = newCloneRecoveryByteArray(env, bytes, size);
  if (!jjobId || !input || env->ExceptionCheck()) {
    if (jjobId) env->DeleteLocalRef(jjobId);
    if (input) env->DeleteLocalRef(input);
    env->ExceptionClear();
    return false;
  }
  jbyteArray result = static_cast<jbyteArray>(env->CallStaticObjectMethod(
      JNIHistorySyncAccess, jhistoryReceiveCloneRecoveryChunk, jjobId,
      static_cast<jlong>(offset), input));
  env->DeleteLocalRef(input);
  env->DeleteLocalRef(jjobId);
  if (env->ExceptionCheck()) {
    LOGAR("javaReceiveCloneRecoveryChunk exception");
    env->ExceptionClear();
    return false;
  }
  const bool accepted = result && env->GetArrayLength(result) > 0;
  if (result) env->DeleteLocalRef(result);
  return accepted;
}

bool javaReceiveCloneRecoveryCancel(const uint8_t *bytes, size_t size) {
  return callCloneRecoveryControl(getenv(), jhistoryReceiveCloneRecoveryCancel,
                                  bytes, size);
}

bool javaReceiveCloneRecoveryCommit(const uint8_t *bytes, size_t size,
                                    int transportCode) {
  if (!bytes || size == 0 || !javaCloneRecoveryBridgeReady()) {
    return false;
  }
  JNIEnv *env = getenv();
  jbyteArray input = newCloneRecoveryByteArray(env, bytes, size);
  if (!input || env->ExceptionCheck()) {
    env->ExceptionClear();
    return false;
  }
  const bool accepted = env->CallStaticBooleanMethod(
      JNIHistorySyncAccess, jhistoryReceiveCloneRecoveryCommit, input,
      static_cast<jint>(transportCode));
  env->DeleteLocalRef(input);
  if (env->ExceptionCheck()) {
    LOGAR("javaReceiveCloneRecoveryCommit exception");
    env->ExceptionClear();
    return false;
  }
  return accepted;
}

std::vector<std::string> javaMirrorCalibrationSensorIds() {
  std::vector<std::string> ids;
  if (!JNICalibrationProfileAccess || !jmirrorProfileSensorIds) return ids;
  JNIEnv *env = getenv();
  auto array = static_cast<jobjectArray>(env->CallStaticObjectMethod(
      JNICalibrationProfileAccess, jmirrorProfileSensorIds));
  if (env->ExceptionCheck()) {
    env->ExceptionClear();
    LOGAR("javaMirrorCalibrationSensorIds exception");
    return ids;
  }
  if (!array) return ids;
  for (jsize i = 0; i < env->GetArrayLength(array); ++i) {
    auto id = static_cast<jstring>(env->GetObjectArrayElement(array, i));
    if (!id) continue;
    const char *chars = env->GetStringUTFChars(id, nullptr);
    if (chars) {
      ids.emplace_back(chars);
      env->ReleaseStringUTFChars(id, chars);
    }
    env->DeleteLocalRef(id);
  }
  env->DeleteLocalRef(array);
  return ids;
}

std::string javaExportCalibrationProfile(const char *serial) {
  if (!serial || !*serial || !JNICalibrationProfileAccess || !jexportCalibrationProfile) {
    return {};
  }
  JNIEnv *env = getenv();
  jstring jserial = env->NewStringUTF(serial);
  jstring jjson = (jstring)env->CallStaticObjectMethod(
      JNICalibrationProfileAccess, jexportCalibrationProfile, jserial);
  env->DeleteLocalRef(jserial);
  if (env->ExceptionCheck()) {
    LOGAR("javaExportCalibrationProfile exception");
    env->ExceptionClear();
    return {};
  }
  if (!jjson) {
    return {};
  }
  const char *chars = env->GetStringUTFChars(jjson, nullptr);
  std::string out = chars ? std::string(chars) : std::string();
  if (chars) {
    env->ReleaseStringUTFChars(jjson, chars);
  }
  env->DeleteLocalRef(jjson);
  return out;
}

void javaImportMirrorCalibrationProfile(const char *serial, const char *json) {
  if (!json || !*json || !JNICalibrationProfileAccess ||
      !jimportMirrorCalibrationProfile) {
    return;
  }
  JNIEnv *env = getenv();
  jstring jjson = env->NewStringUTF(json);
  jstring jserial = serial && *serial ? env->NewStringUTF(serial) : nullptr;
  env->CallStaticBooleanMethod(JNICalibrationProfileAccess,
                               jimportMirrorCalibrationProfile, jjson,
                               jserial);
  if (jserial) {
    env->DeleteLocalRef(jserial);
  }
  env->DeleteLocalRef(jjson);
  if (env->ExceptionCheck()) {
    LOGAR("javaImportMirrorCalibrationProfile exception");
    env->ExceptionClear();
  }
}
void telldoglucose(const char *name, int32_t mgdl, float glu, float rate,
                   int alarm, int64_t mmsec, bool wasnoblue, int64_t startmsec,
                   intptr_t sensorptr, int sensorgen) {
  LOGGER("telldoglucose sensorptr=%p sensorgen=%d\n", sensorptr, sensorgen);
  jstring sname = getenv()->NewStringUTF(name);
  getenv()->CallStaticVoidMethod(JNIApplic, jdoglucose, sname, mgdl, glu, rate,
                                 alarm, mmsec, wasnoblue, startmsec,
                                 (jlong)sensorptr, sensorgen);
  getenv()->DeleteLocalRef(sname);
}

extern bool javaUpdateDevices();
bool javaUpdateDevices() {
  if (!jupdateDevices) {
    LOGAR("jupdateDevices==null");
    return false;
  }
  return getenv()->CallStaticBooleanMethod(JNIApplic, jupdateDevices);
}
/*
extern bool javaUpdateDevices();
bool updateDevices() {
    LOGAR("before deletelast()");
    sensors->deletelast();
    LOGAR("after deletelast()");
    return  javaUpdateDevices();
    } */
void resetWearOS() {
  if (!jresetWearOS) {
    LOGAR("jresetWearOS==null");
  } else
    getenv()->CallStaticVoidMethod(JNIApplic, jresetWearOS);
}
/*
void changedProfile() {
if(!jchangedProfile)  {
   LOGAR("jchangedProfile==null");
   return;
  }
getenv()->CallStaticVoidMethod(JNIApplic,jchangedProfile);
} */
/* Returns a local ref the caller must release, or nullptr when no curve is
   attached. Attaching this thread to the VM is left as late as the original
   code did it: only once there is something to call. */
static jobject getglucosecurve() {
  const std::lock_guard<std::mutex> lock(glucosecurvemutex);
  return glucosecurve ? getenv()->NewLocalRef(glucosecurve) : nullptr;
}

void visiblebutton() {
  if (jobject curve = getglucosecurve()) {
    JNIEnv *env = getenv();
    if (summaryready) {
      LOGAR("call summaryready");
      env->CallVoidMethod(curve, summaryready);
    } else
      LOGAR("didn't find GlucoseCurve");
    env->DeleteLocalRef(curve);
  }
}

void callshowsensorinfo(const char *text, SensorGlucoseData *sensorptr) {
  if (jobject curve = getglucosecurve()) {
    JNIEnv *env = getenv();
    if (showsensorinfo) {
      LOGAR("call showsensorinfo");
      /* These threads are attached as daemons and never return to Java, so
         local refs they create are only reclaimed by deleting them here. */
      jstring jtext = env->NewStringUTF(text);
      env->CallVoidMethod(curve, showsensorinfo, jtext,
                          reinterpret_cast<jlong>(sensorptr));
      env->DeleteLocalRef(jtext);
    } else
      LOGAR("didn't find GlucoseCurve");
    env->DeleteLocalRef(curve);
  }
}

void render() {
  // GlucoseCurve is no longer a GLSurfaceView. Calling its former base-class
  // method ID is invalid JNI and crashed the ICE receiver on srender.
  LOGAR("Render ignored: legacy renderer removed");
}
#endif
extern NVGcontext *genVG;
jint onestep(NVGcontext *genVG);
extern "C" JNIEXPORT jint JNICALL fromjava(step)(JNIEnv *env, jclass obj) {
  return appcurve.onestep(::genVG);
}

extern char localestrbuf[15];

void setlocale(NVGcontext *avg, const char *localestrbuf, const size_t len);

extern "C" JNIEXPORT void JNICALL fromjava(setlocale)(JNIEnv *env, jclass clazz,
                                                      jstring jlocalestr) {
  if (jlocalestr) {
    size_t len = env->GetStringLength(jlocalestr);
    env->GetStringUTFRegion(jlocalestr, 0, len, localestrbuf);
    localestrbuf[2] = '_';
    appcurve.setlocale(genVG, localestrbuf, 5);
  }
}

extern uint32_t starttime;

extern void initopengl(float small, float menu, float density, float headin);

// extern void setdiffcurrent();
extern "C" JNIEXPORT void JNICALL fromjava(initopengl)(JNIEnv *env, jclass obj,
                                                       jfloat small,
                                                       jfloat menu,
                                                       jfloat density,
                                                       jfloat headin) {
  initopengl(small, menu, density, headin);

  //    appcurve.setdiffcurrent(settings->data()->currentRelative);
}

extern "C" JNIEXPORT void JNICALL fromjava(setcurrentRelative)(JNIEnv *env,
                                                               jclass cl,
                                                               jboolean val) {
  settings->data()->currentRelative = val;
  appcurve.setdiffcurrent(val);
}
extern "C" JNIEXPORT jboolean JNICALL fromjava(getcurrentRelative)(JNIEnv *env,
                                                                   jclass cl) {
  return settings->data()->currentRelative;
}

extern std::string_view libdirname;
extern int setfilesdir(const std::string_view filesdir, const char *country);
// #include "curve/shell.h"
extern "C" JNIEXPORT int JNICALL fromjava(setfilesdir)(JNIEnv *env,
                                                       jclass clazz,
                                                       jstring dir,
                                                       jstring jcountry,
                                                       jstring nativedir) {
  {
    size_t nativedirlen = env->GetStringUTFLength(nativedir);
    char *nativebuf = new char[nativedirlen + 1];
    env->GetStringUTFRegion(nativedir, 0, nativedirlen, nativebuf);
    nativebuf[nativedirlen] = '\0';
    libdirname = {nativebuf, nativedirlen};
  }
  size_t filesdirlen = env->GetStringUTFLength(dir);
  jint jdirlen = env->GetStringLength(dir);
  char *filesdirbuf = new char[filesdirlen + 1];
  env->GetStringUTFRegion(dir, 0, jdirlen, filesdirbuf);
  filesdirbuf[filesdirlen] = '\0';
  char *country = localestrbuf + 3;
  if (jcountry && env->GetStringLength(jcountry) >= 2) {
    env->GetStringUTFRegion(jcountry, 0, 2, country);
    country[2] = '\0';
    LOGGER("country=%s\n", country);
  } else {
    LOGAR("country=null\n");
    strcpy(country, "GB");
    country = (char *)"\0";
  }
  auto res = setfilesdir({filesdirbuf, filesdirlen}, country);
  appcurve.setunit(settings->data()->unit);
  appcurve.showcalibrated = settings->data()->DoCalibrate;
  appcurve.allvalues = settings->data()->AllValues;
  return res;
}
extern "C" JNIEXPORT void JNICALL fromjava(setAllValues)(JNIEnv *env, jclass cl,
                                                         jboolean val) {
  settings->data()->AllValues = val;
  appcurve.allvalues = val;
}
extern "C" JNIEXPORT jboolean JNICALL fromjava(getAllValues)(JNIEnv *env,
                                                             jclass cl) {
  return settings->data()->AllValues;
}
/*
extern "C" JNIEXPORT void JNICALL fromjava(calccurvegegs)(JNIEnv *env, jclass
clazz) { calccurvegegs(); setdiffcurrent(settings->data()->currentRelative);
   } */

extern void flingX(float vol);

// extern int translate(float dx,float dy,float yold,float y);
extern "C" JNIEXPORT jint JNICALL fromjava(translate)(JNIEnv *env, jclass clazz,
                                                      jfloat dx, jfloat dy,
                                                      jfloat yold, jfloat y) {
  return appcurve.translate(dx, dy, yold, y);
}

void xscaleGesture(float scalex, float midx);

void prevscr();
void nextscr();

void pressedback();
extern "C" JNIEXPORT void JNICALL fromjava(pressedback)(JNIEnv *env,
                                                        jclass clazz) {
  pressedback();
}
bool isbutton(float x, float y);

extern "C" JNIEXPORT jlong JNICALL fromjava(tap)(JNIEnv *env, jclass clazz,
                                                 jfloat x, jfloat y) {
  return appcurve.screentap(x, y);
}

int64_t longpress(float x, float y);

#include "numhit.hpp"

extern NumHit newhit;
#include "numdisplay.hpp"
#include "nums/num.h"
extern "C" JNIEXPORT jlong JNICALL fromjava(newhit)(JNIEnv *env, jclass clazz) {
  return reinterpret_cast<jlong>(&newhit);
}
extern "C" JNIEXPORT jlong JNICALL fromjava(hittime)(JNIEnv *env, jclass clazz,
                                                     jlong ptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  return num->hit->time;
}

extern "C" JNIEXPORT jfloat JNICALL fromjava(hitvalue)(JNIEnv *env,
                                                       jclass clazz,
                                                       jlong ptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  return num->hit->value;
}
extern "C" JNIEXPORT jint JNICALL fromjava(hittype)(JNIEnv *env, jclass clazz,
                                                    jlong ptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  return num->hit->type;
}
extern "C" JNIEXPORT jint JNICALL fromjava(hitmeal)(JNIEnv *env, jclass clazz,
                                                    jlong ptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  return num->hit->mealptr;
}
extern "C" JNIEXPORT jint JNICALL fromjava(hitexclude)(JNIEnv *env,
                                                       jclass clazz,
                                                       jlong ptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  return num->hit->exclude;
}

int hitremove(int64_t ptr);
extern "C" JNIEXPORT jint JNICALL fromjava(hitremove)(JNIEnv *env, jclass clazz,
                                                      jlong ptr) {
  return hitremove(ptr);
}
extern "C" JNIEXPORT jint JNICALL fromjava(gethitindex)(JNIEnv *env,
                                                        jclass clazz,
                                                        jlong ptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  const NumDisplay *dis = num->numdisplay;
  if (!dis)
    return 1;
  return dis->getindex();
}

extern "C" JNIEXPORT void JNICALL fromjava(hitchange)(JNIEnv *env, jclass thiz,
                                                      jlong ptr, jlong time,
                                                      jfloat value, int type,
                                                      int mealptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  num->numdisplay->numchange(num->hit, time, value, type, mealptr);
}
extern "C" JNIEXPORT void JNICALL fromjava(hitsetmealptr)(JNIEnv *env,
                                                          jclass thiz,
                                                          jlong ptr,
                                                          jint mealptr) {
  NumHit *num = reinterpret_cast<NumHit *>(ptr);
  num->numdisplay->setmealptr(const_cast<Num *>(num->hit), mealptr);
}

extern "C" JNIEXPORT jlong JNICALL fromjava(mkhitptr)(JNIEnv *env, jclass clazz,
                                                      jlong ptr, jint pos) {
  NumDisplay *dis = reinterpret_cast<NumDisplay *>(ptr);
  NumHit *num = new NumHit({dis, dis->startdata() + pos});
  return reinterpret_cast<jlong>(num);
}
extern "C" JNIEXPORT void JNICALL fromjava(freehitptr)(JNIEnv *env, jclass thiz,
                                                       jlong ptr) {
  delete reinterpret_cast<NumHit *>(ptr);
}
extern int duration;
extern "C" JNIEXPORT jlong JNICALL fromjava(getstarttime)(JNIEnv *env,
                                                          jclass clazz) {
  return static_cast<jlong>(appcurve.starttime) * 1000l;
};

extern "C" JNIEXPORT jlong JNICALL fromjava(getendtime)(JNIEnv *env,
                                                        jclass clazz) {
  auto end =
      std::min(appcurve.starttime + appcurve.duration, (uint32_t)time(nullptr));
  return static_cast<jlong>(end) * 1000l;
};

extern uint32_t mintime();
extern "C" JNIEXPORT jlong JNICALL fromjava(oldestdatatime)(JNIEnv *env,
                                                            jclass thiz) {
  return static_cast<jlong>(mintime()) * 1000l;
}

void stopsearch();
extern "C" JNIEXPORT void JNICALL fromjava(stopsearch)(JNIEnv *env,
                                                       jclass clazz) {
  stopsearch();
}
int nextforward();
extern "C" JNIEXPORT jint JNICALL fromjava(latersearch)(JNIEnv *env,
                                                        jclass clazz) {
  return appcurve.nextforward();
}
int nextpast();
extern "C" JNIEXPORT jint JNICALL fromjava(earliersearch)(JNIEnv *env,
                                                          jclass clazz) {
  return appcurve.nextpast();
}

extern int carbotype;
extern "C" JNIEXPORT jint JNICALL fromjava(search)(JNIEnv *env, jclass clazz,
                                                   jint type, jfloat under,
                                                   jfloat above, jint frommin,
                                                   jint tomin, jboolean forward,
                                                   jstring jregingr,
                                                   jfloat amount) {
  const char *regingr = nullptr;
  if (jregingr != nullptr && type == carbotype) {
    regingr = env->GetStringUTFChars(jregingr, nullptr);
    if (regingr == nullptr) {

      return 3;
    }
  }
  jint res = appcurve.searchcommando(type, under, above, frommin, tomin,
                                     forward, regingr, amount);
  if (regingr)
    env->ReleaseStringUTFChars(jregingr, regingr);
  return res;
}

extern "C" JNIEXPORT void JNICALL fromjava(movedate)(JNIEnv *env, jclass clazz,
                                                     jlong milli, jint year,
                                                     jint month, jint day) {
  time_t tim = milli / 1000LL;
  struct tm stm{};
  localtime_r(&tim, &stm);
  stm.tm_year = year - 1900;
  stm.tm_mon = month;
  stm.tm_mday = day;
  time_t timto = mktime(&stm);
  appcurve.setstarttime(appcurve.starttime +
                        uint32_t((int64_t)timto - (int64_t)tim));
  appcurve.begrenstijd();
};
extern "C" JNIEXPORT void JNICALL fromjava(setStartTime)(JNIEnv *env,
                                                         jclass clazz,
                                                         jlong milli) {
  appcurve.setstarttime(milli / 1000LL);
  appcurve.begrenstijd();
};
extern "C" JNIEXPORT void JNICALL fromjava(prevday)(JNIEnv *env, jclass obj,
                                                    jint val) {
  appcurve.prevdays(val);
}

extern "C" JNIEXPORT void JNICALL fromjava(nextday)(JNIEnv *env, jclass obj,
                                                    jint val) {
  appcurve.nextdays(val);
}
/*
extern "C" JNIEXPORT jlong JNICALL fromjava(lastpoll)(JNIEnv *env, jclass thiz)
{ const SensorGlucoseData *hist=sensors->getSensorData(); const ScanData
*glu=hist->lastpoll() ; if(glu) return (((jlong)glu->g)<<32)|(jlong)glu->t; else
      return 0LL;
   }*/
// #include "oldest.hpp"
#ifndef WEAROS
void numfirstpage();
extern "C" JNIEXPORT void JNICALL fromjava(firstpage)(JNIEnv *env,
                                                      jclass thiz) {
  numfirstpage();
}

uint32_t maxtime();
extern "C" JNIEXPORT void JNICALL fromjava(lastpage)(JNIEnv *env, jclass thiz) {
  appcurve.numpagenum(maxtime());
}

extern "C" JNIEXPORT void JNICALL fromjava(endnumlist)(JNIEnv *env,
                                                       jclass thiz) {
  appcurve.endnumlist();
}
#endif
extern int showui;
extern "C" JNIEXPORT jboolean JNICALL fromjava(getsystemUI)(JNIEnv *env,
                                                            jclass thiz) {
  return showui;
}
int64_t openNums(std::string_view numpath, int64_t ident);

extern pathconcat numbasedir;
extern "C" JNIEXPORT jlong JNICALL fromjava(openNums)(JNIEnv *env, jclass thiz,
                                                      jstring jbase,
                                                      jlong ident) {
  LOGAR("start openNums");
  jint len = env->GetStringUTFLength(jbase);
  int blen = numbasedir.length();
  int alllen = len + blen + 1;
  char base[alllen + 1];
  memcpy(base, numbasedir.data(), blen);
  base[blen++] = '/';
  jint jlen = env->GetStringLength(jbase);
  env->GetStringUTFRegion(jbase, 0, jlen, base + blen);
  base[alllen] = '\0';
  const auto res = openNums(string_view(base, alllen), ident);
  LOGAR("end openNums");
  return res;
}
extern "C" JNIEXPORT void JNICALL fromjava(setlastcolor)(JNIEnv *env,
                                                         jclass thiz,
                                                         jint color) {
  if (appcurve.lasttouchedcolor < 0)
    return;
  appcurve.setcolor(appcurve.lasttouchedcolor, hexcoloralpha((uint32_t)color));
}
extern "C" JNIEXPORT jint JNICALL fromjava(getlastcolor)(JNIEnv *env,
                                                         jclass thiz) {
  if (appcurve.lasttouchedcolor < 0)
    return 0xFFFFFFFF;
  return fromNVGcolor(appcurve.getcolor(appcurve.lasttouchedcolor));
}
#ifndef WEAROS
extern bool makepercetages();
extern "C" JNIEXPORT jboolean JNICALL fromjava(makepercentages)(JNIEnv *env,
                                                                jclass thiz) {
  return makepercetages();
}
extern int numlist;
extern "C" JNIEXPORT void JNICALL fromjava(makenumbers)(JNIEnv *env,
                                                        jclass thiz) {
  if (!numlist) {
    appcurve.numiterinit();
    numlist = 1;
  }
}
#endif
/*
static float screenwidthcm=0;
//extern bool iswatch;
*/
#define defdisplay(kind)                                                       \
  extern "C" JNIEXPORT jboolean JNICALL fromjava(getshow##kind)(JNIEnv * env,  \
                                                                jclass thiz) { \
    return appcurve.show##kind;                                                \
  }                                                                            \
  extern "C" JNIEXPORT void JNICALL fromjava(setshow##kind)(                   \
      JNIEnv * env, jclass thiz, jboolean val) {                               \
    appcurve.show##kind = val;                                                 \
    settings->data()->show##kind = val;                                        \
  }

defdisplay(scans) defdisplay(meals) defdisplay(histories) defdisplay(stream)
    defdisplay(numbers) defdisplay(calibrated)
#ifdef WEAROS
        void setInitText(const char *message) {
  getenv()->CallStaticVoidMethod(JNIApplic, jsetinittext,
                                 getenv()->NewStringUTF(message));
}
bool rmInitLayout() {
  getenv()->CallStaticVoidMethod(JNIApplic, jrminitlayout);
  return true;
}
#endif
void speak(const char *message) {
  if (message)
    getenv()->CallStaticVoidMethod(JNIApplic, jspeak,
                                   getenv()->NewStringUTF(message));
  else {
    LOGAR("speak(null)");
  }
}
extern void toGarmin(int base);
void toGarmin(int base) {
#ifndef WEAROS
  if (settings->data()->usegarmin)
    getenv()->CallStaticVoidMethod(JNIApplic, jtoGarmin, !base);
#endif
}
void Garmindeletelast(int base, int pos, int end) {
#ifndef WEAROS
  if (settings->data()->usegarmin)
    getenv()->CallStaticVoidMethod(JNIApplic, jGarmindeletelast, !base, pos,
                                   end);
#endif
}

/*
void toCalendar(const char *message) {
if(message)
   getenv()->CallStaticVoidMethod(JNIApplic,jtoCalendar,getenv()->NewStringUTF(message));
else {
   LOGAR("toCalendar(null)");
   }
} */

#ifndef DONTTALK
extern bool speakout;
extern "C" JNIEXPORT void JNICALL fromjava(settouchtalk)(JNIEnv *env,
                                                         jclass thiz,
                                                         jboolean val) {

  settings->data()->talktouchset(val);
  speakout = val;
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(gettouchtalk)(JNIEnv *env,
                                                             jclass thiz) {
  return speakout;
}
extern "C" JNIEXPORT void JNICALL fromjava(setspeakmessages)(JNIEnv *env,
                                                             jclass thiz,
                                                             jboolean val) {

  settings->data()->speakmessagesset(val);
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(speakmessages)(JNIEnv *env,
                                                              jclass thiz) {
  return settings->data()->speakmessagesget();
}
extern "C" JNIEXPORT void JNICALL fromjava(setspeakalarms)(JNIEnv *env,
                                                           jclass thiz,
                                                           jboolean val) {

  settings->data()->speakalarmsset(val);
}

extern "C" JNIEXPORT jboolean JNICALL fromjava(speakalarms)(JNIEnv *env,
                                                            jclass thiz) {
  return settings->data()->speakalarmsget();
}
// extern   const SensorGlucoseData *getlaststream(const uint32_t nu);
extern std::pair<const SensorGlucoseData *, int>
getlaststream(const uint32_t nu);
extern "C" JNIEXPORT jlong JNICALL fromjava(saylastglucose)(JNIEnv *env,
                                                            jclass thiz) {
  if (speakout) {
    LOGAR("saylastglucose start");
    const uint32_t nu = time(nullptr);
    const auto [hist, _] = getlaststream(nu);
    if (!hist) {
      LOGAR("getlaststream(nu)=null");
      return 0;
    }
    const ScanData *poll = hist->lastValidStream();
    if (!poll) {
      LOGAR("no stream");
      return 0L;
    }
    if (poll->gettime() < (nu - maxbluetoothage)) {
      LOGGER("old value %d\n", poll->gettime());
      return poll->gettime() * 1000L;
    }

    const auto nonconvert = poll->getmgdL();
    if (!nonconvert) {
      LOGAR("glucose = 0");
      return 0L;
    }
    constexpr const int maxvalue = 120;
    char value[maxvalue];
    // auto trend=usedtext->trends[poll->tr];
    const auto trend = usedtext->getTrendName(poll->tr);
    memcpy(value, trend.data(), trend.size());
    char *ptr = value + trend.size();
    *ptr++ = '\n';
    const float glucosevalue = gconvert(nonconvert * 10);
    snprintf(ptr, maxvalue + value - ptr, gformat, glucosevalue);
    LOGGER("saylastglucose %s\n", value);
    speak(value);
  }
  return -1L;
}
#endif
#ifndef WEAROS
// MENUS functions:
extern "C" JNIEXPORT jboolean JNICALL fromjava(getsystemui)(JNIEnv *env,
                                                            jclass thiz) {
  return showui;
}
extern "C" JNIEXPORT void JNICALL fromjava(setsystemui)(JNIEnv *env,
                                                        jclass thiz,
                                                        jboolean val) {
  showui = val;
  settings->setui(showui);
}

extern "C" JNIEXPORT void JNICALL fromjava(settonow)(JNIEnv *env, jclass thiz) {
  auto max = time(nullptr);
  appcurve.setstarttime(max - appcurve.duration * 3 / 5);
}

extern struct lastscan_t scantoshow;
extern "C" JNIEXPORT jboolean JNICALL fromjava(showlastscan)(JNIEnv *env,
                                                             jclass thiz) {
  int lastsensor = sensors->lastscanned();
  if (lastsensor >= 0) {
    const SensorGlucoseData *hist = sensors->getSensorData(lastsensor);
    if (hist) {
      const ScanData *scan = hist->lastscan();
      const uint32_t nu = time(nullptr);
      if (scan && scan->valid() && ((nu - scan->t) < (60 * 60 * 5))) {
        scantoshow = {lastsensor, scan, nu};
        return true;
      }
    }
  }
  return false;
}

extern int statusbarheight;
extern int statusbarleft, statusbarright;
extern "C" JNIEXPORT void JNICALL fromjava(systembar)(JNIEnv *env, jclass thiz,
                                                      jint left, jint top,
                                                      jint right, jint bottom) {
  appcurve.statusbarheight = top;
  appcurve.statusbarleft = left;
  appcurve.statusbarright = right;
  appcurve.dbottom = bottom;
  //  resizescreen(width, height,width);
  appcurve.withbottom();
}

#include "fromjava.h"
extern bool fixatey;

extern bool showsummarygraph;
extern "C" JNIEXPORT void JNICALL fromjava(summarygraph)(JNIEnv *env,
                                                         jclass clazz,
                                                         jboolean val) {
  showsummarygraph = val;
  if (val) {
    fixatey = false;
  } else {
    fixatey = settings->data()->fixatey;
  }
}

extern int daystoanalyse;
extern bool mkpercentiles(int days);
extern "C" JNIEXPORT void JNICALL fromjava(analysedays)(JNIEnv *env,
                                                        jclass clazz,
                                                        jint days) {
  daystoanalyse = days;
  mkpercentiles(days);
  LOGGER("end analysedays(%d)\n", days);
}
extern "C" JNIEXPORT jint JNICALL fromjava(getAnalysedays)(JNIEnv *env,
                                                           jclass clazz) {
  return daystoanalyse;
}

extern bool showpers;
extern "C" JNIEXPORT void JNICALL fromjava(endstats)(JNIEnv *env,
                                                     jclass clazz) {
  showpers = 0;
  appcurve.begrenstijd();
}
#include "net/watchserver/Getopts.hpp"
extern int getminutes(time_t tim);
extern "C" JNIEXPORT jlong JNICALL fromjava(percentileEndtime)(JNIEnv *env,
                                                               jclass clazz,
                                                               jint days) {
  const uint32_t endtime = appcurve.starttime + appcurve.duration;
  const uint32_t startday = endtime - getminutes(endtime) * 60;
  const uint32_t endday = startday + daysecs - 1;
  Getopts opts;
  opts.end = endday;
  opts.start = endday - days * daysecs;
  return endtime;
}

#endif
extern "C" JNIEXPORT void JNICALL fromjava(setInvertColors)(JNIEnv *env,
                                                            jclass cl,
                                                            jboolean val) {
  appcurve.setinvertcolors(val);
}

#if defined(JUGGLUCO_APP) && !defined(WEAROS)
extern bool exportdata(uint32_t starttime, uint32_t duration, int type, int fd,
                       float days);
extern "C" JNIEXPORT jboolean JNICALL fromjava(exportdata)(JNIEnv *env,
                                                           jclass cl, jint type,
                                                           jint fd,
                                                           jfloat days) {
  return exportdata(appcurve.starttime, appcurve.duration, type, fd, days);
}
#endif

extern bool fixatex;
extern "C" JNIEXPORT void JNICALL fromjava(setfixatex)(JNIEnv *env, jclass cl,
                                                       jboolean val) {
  settings->data()->fixatex = val;
  fixatex = val;
  settings->data()->duration = appcurve.duration;
}
void setallunit(int unit) {
  settings->setunit(unit);
  appcurve.setunit(unit);
}
extern "C" JNIEXPORT void JNICALL fromjava(setunit)(JNIEnv *env, jclass cl,
                                                    jint unit) {
  setallunit(unit);
}

extern "C" JNIEXPORT void JNICALL fromjava(openSettingsActivity)(JNIEnv *env,
                                                                 jclass cl) {
  if (JNIMainActivity && jopenSettingsPanel) {
    env->CallStaticVoidMethod(JNIMainActivity, jopenSettingsPanel);
  } else {
    LOGAR("JNIMainActivity or jopenSettingsPanel not initialized");
  }
}

extern "C" JNIEXPORT void JNICALL fromjava(openSensorListActivity)(JNIEnv *env,
                                                                   jclass cl) {
  if (JNIMainActivity && jopenSensorListPanel) {
    env->CallStaticVoidMethod(JNIMainActivity, jopenSensorListPanel);
  } else {
    LOGAR("JNIMainActivity or jopenSensorListPanel not initialized");
  }
}

extern "C" JNIEXPORT void JNICALL fromjava(startQrScanActivity)(JNIEnv *env,
                                                                jclass cl) {
  if (JNIMainActivity && jlaunchQrScan) {
    env->CallStaticVoidMethod(JNIMainActivity, jlaunchQrScan);
  } else {
    LOGAR("JNIMainActivity or jlaunchQrScan not initialized");
  }
}
