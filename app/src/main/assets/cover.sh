#!/system/bin/sh
# Fold Duo: rozsvieti vonkajší displej už počas zatvárania.
#
# Fold 8 prepne na vonkajší displej až pri úplnom zavretí. Tento skript beží s
# právami adb, sleduje uhol pántu v systémovom logu a pri zvolenom uhle povie
# systému "zavreté" (cmd device_state base-state 0). Po zavretí, pri otvorení
# späť alebo najneskôr po HOLD sekundách vráti riadenie systému.
# Nič nemení natrvalo; reštart telefónu ho ukončí.
# Technika: Duo Open for Galaxy (MIT).
#
# Použitie: sh foldduo.sh start [uhol] | stop

D=${FOLDDUO_DIR:-/data/local/tmp}
PIDFILE=$D/foldduo.pid
ON=$D/foldduo.on
HOLD=6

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

engage() {
    n=$((n + 1))
    echo "$n" > "$ON"
    if ! cmd device_state base-state 0 >/dev/null 2>&1; then
        release
        return
    fi
    # Poistka: nech sa stane čokoľvek, systém dostane riadenie späť.
    ( sleep $HOLD; [ "$(cat "$ON" 2>/dev/null)" = "$n" ] && release ) &
}

# $1 = nový uhol, $2 = predošlý uhol toho istého snímača
angle() {
    if [ -f "$ON" ]; then
        [ "$1" -ge $((LIMIT + 12)) ] && release
    elif [ "$1" -le "$LIMIT" ] && [ "$1" -ge 15 ] && [ "$1" -le $(($2 - 5)) ]; then
        engage
    fi
}

watch() {
    f=0
    l=0
    logcat -b main -v brief -T 1 -s sensors-hal:I | while read -r line; do
        case "$line" in
            *"]folding_angle device_mode("*"-> 1)"*)
                f=0
                l=0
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

LIMIT=${2:-80}
case "$LIMIT" in ''|*[!0-9]*) LIMIT=80 ;; esac
[ "$LIMIT" -gt 120 ] && LIMIT=120
[ "$LIMIT" -lt 25 ] && LIMIT=25

case "$1" in
    start)
        stop
        if ! cmd device_state print-states >/dev/null 2>&1; then
            echo "CHYBA: telefon nedovolil ovladat displeje"
            exit 1
        fi
        setsid sh "$0" run "$LIMIT" >/dev/null 2>&1 </dev/null &
        sleep 1
        p=$(cat "$PIDFILE" 2>/dev/null)
        if [ -n "$p" ] && [ -d "/proc/$p" ]; then
            echo "Fold Duo: bezi, vonkajsi displej sa zapne pri $LIMIT stupnoch"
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
        echo "Pouzitie: start [uhol] | stop"
        ;;
esac
