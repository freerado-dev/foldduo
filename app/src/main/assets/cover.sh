#!/system/bin/sh
# Fold Duo: prepne displeje skôr, než by to spravil samotný Fold 8.
#
# Pri zatváraní zapne Fold vonkajší displej až po úplnom zavretí, pri otváraní
# vnútorný až okolo 85°. Tento skript beží s právami adb, sleduje uhol pántu v
# systémovom logu a pri zvolenom uhle povie systému "zavreté" alebo
# "pootvorené" (cmd device_state base-state). Keď skutočná poloha dobehne, pri
# otočení pohybu alebo najneskôr po časovom limite vráti riadenie systému.
# Nič nemení natrvalo; reštart telefónu ho ukončí.
# Technika: Duo Open for Galaxy (MIT).
#
# Uhly posiela appka cez log (značka FoldDuoCtl) a skript si ich pamätá, takže
# sa menia priamo v nej. Skript poslúcha len riadky zapísané appkou.
#
# Použitie: sh foldduo.sh start [uhol vonkajšieho] [uhol vnútorného] | stop
# (0 = nechať na systém)

D=${FOLDDUO_DIR:-/data/local/tmp}
PIDFILE=$D/foldduo.pid
ON=$D/foldduo.on
CONF=$D/foldduo.conf
HOLD_COVER=6
HOLD_INNER=20

release() {
    rm -f "$ON"
    cmd device_state base-state reset >/dev/null 2>&1
}

stop() {
    if [ -f "$PIDFILE" ]; then
        p=$(cat "$PIDFILE")
        if [ -n "$p" ] && grep -q foldduo "/proc/$p/cmdline" 2>/dev/null; then
            kill -9 "-$p" 2>/dev/null
        fi
        rm -f "$PIDFILE"
    fi
    release
}

say() {
    log -t FoldDuoHelper "$1" </dev/null
}

# $1 = vonkajší, $2 = vnútorný; nezmysly nahradí predvolenými
set_angles() {
    LIMIT=$1
    INNER=$2
    case "$LIMIT" in ''|*[!0-9]*|????*) LIMIT=80 ;; esac
    case "$INNER" in ''|*[!0-9]*|????*) INNER=60 ;; esac
    [ "$LIMIT" -gt 120 ] && LIMIT=120
    [ "$LIMIT" -gt 0 ] && [ "$LIMIT" -lt 25 ] && LIMIT=25
    [ "$INNER" -gt 0 ] && [ "$INNER" -lt 25 ] && INNER=25
    [ "$INNER" -gt 80 ] && INNER=0
    BACK=$INNER
    [ "$BACK" -eq 0 ] && BACK=85
    return 0
}

# $1 = "cover=90 inner=60" od appky
from_app() {
    c=${1#cover=}
    c=${c%% *}
    i=${1##*inner=}
    if [ "$c $i" != "$LIMIT $INNER" ]; then
        set_angles "$c" "$i"
        echo "$LIMIT $INNER" > "$CONF"
    fi
    say "alive $LIMIT $INNER"
}

# $1 = stav (0 zavreté, 2 pootvorené), $2 = časový limit
engage() {
    n=$((n + 1))
    kind=$1
    echo "$n" > "$ON"
    if ! cmd device_state base-state "$1" >/dev/null 2>&1 </dev/null; then
        release
        return
    fi
    # Poistka: nech sa stane čokoľvek, systém dostane riadenie späť.
    ( sleep "$2"; [ "$(cat "$ON" 2>/dev/null)" = "$n" ] && release ) &
}

# $1 = nový uhol, $2 = predošlý uhol toho istého snímača
angle() {
    up=0
    down=0
    [ "$1" -ge $(($2 + 5)) ] && up=1
    [ "$1" -le $(($2 - 5)) ] && down=1
    if [ -f "$ON" ] && [ "$kind" = 0 ]; then
        # Zatváranie si si rozmyslel: vnútorný displej späť.
        [ $up = 1 ] && [ "$1" -ge "$BACK" ] && release
    elif [ -f "$ON" ]; then
        # Skutočná poloha dobehla, alebo si otváranie zrušil.
        if [ "$1" -ge 95 ]; then
            release
        elif [ $down = 1 ] && [ "$1" -le $((INNER - 10)) ]; then
            release
        fi
    elif [ $down = 1 ] && [ "$1" -le "$LIMIT" ] && [ "$1" -ge 15 ] && [ $shut = 0 ]; then
        engage 0 $HOLD_COVER
    elif [ $up = 1 ] && [ $shut = 1 ] && [ "$INNER" -gt 0 ] && [ "$1" -ge "$INNER" ] && [ "$1" -lt 85 ]; then
        engage 2 $HOLD_INNER
    fi
    # Nad 85° má vnútorný displej sám Fold; od zavretia dovtedy je na rade vonkajší.
    [ "$1" -ge 88 ] && shut=0
}

watch() {
    f=0
    l=0
    shut=0
    kind=0
    case "$(cmd device_state print-state 2>/dev/null </dev/null)" in 0*) shut=1 ;; esac
    [ -f "$CONF" ] && read -r LIMIT INNER < "$CONF" && set_angles "$LIMIT" "$INNER"
    # Appka na pozdrav odpovie svojimi uhlami.
    ( sleep 1; say hello ) &
    logcat -b main -v brief -v uid -T 1 -s sensors-hal:I FoldDuoCtl:V | while read -r line; do
        case "$line" in
            ?/FoldDuoCtl*"($APPUID:"*"): cover="*" inner="*)
                from_app "cover=${line##*: cover=}"
                ;;
            *"]folding_angle device_mode("*"-> 1)"*)
                f=0
                l=0
                shut=1
                [ -f "$ON" ] && { sleep 0.4; release; }
                ;;
            *"]folding_angle ts="*"value ["*)
                v=${line##*value \[}
                v=${v%%/*}
                v=${v// /}
                case "$v" in ''|*[!0-9]*) continue ;; esac
                angle "$v" "$f"
                f=$v
                ;;
            *"]lid_angle_fusion ts="*"value ["*)
                v=${line##*value \[}
                v=${v#*/}
                v=${v%%/*}
                v=${v// /}
                case "$v" in ''|*[!0-9]*) continue ;; esac
                angle "$v" "$l"
                l=$v
                ;;
        esac
    done
}

APPUID=$(pm list packages -U sk.freerado.foldduo 2>/dev/null </dev/null | sed -n 's/^package:sk\.freerado\.foldduo uid:\([0-9]*\).*/\1/p')
LIMIT=80
INNER=60
[ -f "$CONF" ] && read -r LIMIT INNER < "$CONF"
set_angles "${2:-$LIMIT}" "${3:-$INNER}"

case "$1" in
    start)
        stop
        echo "$LIMIT $INNER" > "$CONF"
        if ! cmd device_state print-states >/dev/null 2>&1; then
            echo "CHYBA: telefon nedovolil ovladat displeje"
            exit 1
        fi
        setsid sh "$0" run "$LIMIT" "$INNER" >/dev/null 2>&1 </dev/null &
        sleep 1
        p=$(cat "$PIDFILE" 2>/dev/null)
        if [ -n "$p" ] && [ -d "/proc/$p" ]; then
            echo "Fold Duo: bezi, vonkajsi displej pri $LIMIT, vnutorny pri $INNER stupnoch"
        else
            echo "CHYBA: pomocnik sa nespustil"
            exit 1
        fi
        ;;
    stop)
        stop
        echo "Fold Duo: pomocnik vypnuty"
        ;;
    run)
        echo $$ > "$PIDFILE"
        trap '' HUP
        n=0
        while true; do
            watch
            release
            sleep 2
        done
        ;;
    *)
        echo "Pouzitie: start [uhol vonkajsieho] [uhol vnutorneho] | stop"
        ;;
esac
