#include "config.h"
#ifdef SPANISH
#include "jugglucotext.hpp"
#ifndef WEAROS
constexpr static std::string_view eslabels[] = {
    "Carbohidra", "Dextrosa",  "Ins rápida", "Insu lenta",
    "Bicicleta",  "Caminar", "Sangre"};
constexpr static Shortcut_t esshortinit[] = {{"Pan", .48},
                                             {"Bollo pasa1", .56f},
                                             {"Bollo pasa2", .595f},
                                             {"Uvas", .165f},
                                             {"Yogur fruta", .058f},
                                             {"Arroz", .75f},
                                             {"Macarrones", .65f},
                                             {"Tomate", .03f},
                                             {"Mezcla mex", .078f},
                                             {"Zumo fruta", .109f},
                                             {"Polvo isot.", .873f},
                                             {"Mix zanahor", .07f},
                                             {"Champiñón", .07300000f}};
#endif

extern jugglucotext estext;

jugglucotext estext{
    .daylabel = {"Dom", "Lun", "Mar", "Mie", "Jue", "Vie", "Sab"},
    .speakdaylabel = {"Domingo", "Lunes", "Martes", "Miércoles", "Jueves",
                      "Viernes", "Sábado"},
    .monthlabel = {"Ene", "Feb", "Mar", "Abr", "May", "Jun", "Jul", "Ago",
                   "Sep", "Oct", "Nov", "Dic"},

    .scanned = "Escaneado",
    .readysecEnable = "Sensor listo en %d minutos. Vuelve a escanear para "
                      "activar la transmisión.",
    .readysec = "Sensor listo en %d minutos.",
    .networkproblem = "No hay glucosa del espejo",
    .enablebluetooth = "Habilitar Bluetooth",
    .useBluetoothOff = "'Usar Bluetooth' desactivado",
    .noconnectionerror = ": Sin conexión",
    .stsensorerror = ": Error del sensor",
    .streplacesensor = ": ¿Reemplazar el sensor?",
    .endedformat = "%s dejó de funcionar. estado=%d",
    .notreadyformat = "%s no está listo. estado=%d",
#ifndef WEAROS
    .median = "Mediana",
    .middle = "Media",
#endif
    .history = "Historial",
    // .historyinfo="Una vez cada 15 minutos.\nSe recuerdan en el sensor durante
    // 8 horas.\nAl escanearlos, se transfieren a este programa.\nSensor: ",
    // .history3info="Una vez cada 5 minutos.\nSe recuerdan en el sensor durante
    // 14 días.\nSe transfieren por Bluetooth a este programa.\nSensor: ",
    .sensorstarted = "Iniciado:",
    .lastscanned = "Último escaneado:",
    .laststream = "Última transmisión:",
    .sensorends = "Finaliza oficialmente: ",
    .sensorexpectedend = "Finalización prevista: ",
#ifndef WEAROS
    .newamount = "Nueva cantidad",
    .averageglucose = "Glucosa promedio: ",
    .duration = "Duración: %.1f días",
    .timeactive = "%.1f%% del tiempo activo",
    .nrmeasurement = "Número de mediciones: %d",
    .EstimatedA1C = "A1C estimada: %.1f%% (%d mmol/mol)",
    .GMI = "Indicador de gestión de glucosa: %.1f%% (%d mmol/mol)",
    .SD = "SD: %.2f",
    .glucose_variability = "Variabilidad de la glucosa: %.1f%%",
    .menustr0 = {"Interfaz        ", "Menús", "Reloj", "Sensor", "Ajustes",
#if defined(SIBIONICS)
                 "Foto",
#else
                 "Acerca",
#endif
                 "Cerrar", "Detener alarma"},
    .menustr1 = {"Exportar", "Espejo", estext.newamount, "Lista",
                 "Estadísticas", "Hablar", "Flotante        "},
    .menustr2 = {"Calibrado", "Escaneos", "Transmisión", "Historial", "Cantidades",
                 "Comidas", "Modo oscuro         "},

    .menustr3 = {hourminstr, "Buscar", "Fecha", "Día atrás", "Día después",
                 "Semana atrás", "Semana despues"},
#else
    .amount = "Cantidad",
    .menustr0 = {"        Espejo", "Sensor", "Pantalla", "Ajustes",
                 "Detener alarma"},
    .menustr2 = {"Fecha ", hourminstr, "Día atrás               ",
                 estext.amount},
#endif

    .scanerrors = {{"Error de escaneo (%d)", "Intentar de nuevo"},
                   {"Error de instalación", "?"},
                   {"Error de procesamiento de datos", "Intentar de nuevo"},
                   {"Activando sensor", ""},
                   {"El sensor ha finalizado definitivamente", ""},

                   {"Sensor listo en", "%d minutos"},
                   {"Error de sensor (373)", "Intentar de nuevo más tarde"},
                   {"Nuevo sensor inicializado",
                    "Escanear de nuevo para usarlo"},
                   {"", "Bloquea el tacto durante el escaneo"},
                   {"", ""},
                   {"Error de inicialización de biblioteca",
                    "¿Faltan bibliotecas compartidas?"},
                   {"Clase Error de inicialización", "Haz algo"},
                   {"El procedimiento tarda demasiado", "Se cerrará la aplicación"},
                   {"Reemplazar sensor (365)",
                    "Tu sensor no funciona. Retíralo y "
                    "pon uno nuevo."},
                   {"Reemplazar sensor (368)",
                    "Tu sensor no funciona. Retíralo y "
                    "pon uno nuevo."},
                   {"", ""},
                   {"Error de escaneo", "Inténtalo de nuevo"}},

    .libre3scanerror = {"FreeStyle Libre 3, error de escaneo",
                        "Inténtalo de nuevo"},
    .libre3wrongID =
        {"Error, ¿ID de cuenta incorrecta?",
         R"(Debería ser el mismo que cuando se activa el sensor. Usa el menú izquierdo->Ajustes->Intercambiar datos->Libreview->"Obtener ID de cuenta" para recuperarlo de Libreview.)"},
    .libre3scansuccess = {"Sensor FreeStyle Libre 3",
                          "Juggluco recibirá ahora los valores de glucosa"},
    .unknownNFC = {"Error de escaneo NFC no reconocido", "Inténtalo de nuevo"},
    .nolibre3 =
        {"Sensor FreeStyle Libre 3",
         "Descarga la versión correcta desde "
         "https://www.juggluco.nl/download.html"},
    .libre3zeroID =
        {"Error: ¿ID de cuenta cero?",
         R"(Usa el menú izquierdo->Ajustes->Intercambiar datos->Libreview->"Obtener ID de cuenta" para establecer un ID de cuenta distinto de cero.)"},
    .needsandroid8 = "Requiere Android 8 o superior"sv,
#ifndef WEAROS
    .advancedstart = R"(<h1>Dispositivo modificado</h1>
<p>Una de las bibliotecas utilizadas por esta aplicación tiene un ERROR que hace que
se bloquee si detecta ciertos archivos. Tu dispositivo contiene algunos de
estos archivos. Este programa contiene un truco para evitar este ERROR, pero
probablemente sea mejor hacer que estos archivos sean indetectables de alguna otra
manera. Magisk, por ejemplo, tiene la opción de ocultar el root para ciertas
aplicaciones (Magiskhide o Denylist) y cambiar su propio nombre, ambos
son necesarios. En tu caso tiene problemas con el siguiente archivo)",
    .add_s = true,
    .shortinit = esshortinit,
    .labels = eslabels,
#endif
#ifndef DONTTALK
    .checked = "marcado",
    .unchecked = "no marcado",
    .Undetermined = ""sv,
    .FallingQuickly = "Bajando rápido"sv,
    .Falling = "Bajando"sv,
    .Stable = "Cambiando lentamente"sv,
    .Rising = "Subiendo"sv,
    .RisingQuickly = "Subiendo rápido"sv,
#endif
    .receivingpastvalues = "Recibiendo valores antiguos"sv,
    .receivingdata = "Recibiendo datos"sv,
    .unsupportedSibionics = "Sensor Sibionics no compatible"sv,
    .waitingforconnection = "Esperando conexión"sv,
    .deleted = "Eliminado"sv,
    .nolocationpermission = "Se necesita permiso de ubicación"sv,
    .nonearbydevicespermission = "Se necesita permiso de dispositivos cercanos"sv

    ,
    .summarygraph = "Resumen gráfico"sv,
    .logdays = "Registro diario"sv,
    .unhide = "Mostrar"sv

}

;

#include "logs.hpp"
addlang(es);
#endif
