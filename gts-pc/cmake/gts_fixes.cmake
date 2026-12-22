# Correctifs appliqués aux sources GTS d'origine, sans toucher au dépôt amont :
# une copie corrigée est écrite dans le dossier de build et compilée à sa place.
#
# oscilloscope.c — test de snapback qui s'arrête tout de suite
#   Le compteur « temps passé au centre » (timeStickInOrigin) n'est pas remis à zéro quand un
#   nouvel enregistrement démarre : il garde les 25 ms de la mesure précédente. Sur console, le
#   stick est lu ~2000 fois/s et passe par des valeurs intermédiaires qui remettent le compteur à
#   zéro, donc rien ne se voit. Avec l'adaptateur USB (un rapport toutes les 1 à 8 ms), le stick
#   peut passer de 90 à moins de 15 entre deux rapports : l'enregistrement s'arrête alors dès le
#   premier échantillon, avec seulement les 25 ms ajoutées avant le lâcher.
#
# gts_apply_fixes(<dossier amont> <dossier de sortie> <variable liste de sources>)
function(gts_apply_fixes upstream outdir sources_var)
    set(src "${upstream}/source/submenu/oscilloscope.c")
    file(READ "${src}" text)
    set(anchor "\t\t\tif (recordingInProgress) {\n\t\t\t\t// assign first value\n")
    string(FIND "${text}" "${anchor}" pos)
    if(pos EQUAL -1)
        message(FATAL_ERROR "gts_fixes: oscilloscope.c a changé en amont, correctif à revoir")
    endif()
    string(REPLACE "${anchor}"
        "${anchor}\t\t\t\t// PhobGCC Tool (portage PC) : nouvel enregistrement, le compteur repart de zéro\n\t\t\t\ttimeStickInOrigin = 0;\n"
        text "${text}")
    file(MAKE_DIRECTORY "${outdir}")
    set(dst "${outdir}/oscilloscope.c")
    file(WRITE "${dst}.tmp" "${text}")
    configure_file("${dst}.tmp" "${dst}" COPYONLY)   # réécrit seulement si le contenu change
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${src}")
    set(list ${${sources_var}})
    list(REMOVE_ITEM list "${src}")
    list(APPEND list "${dst}")
    set(${sources_var} ${list} PARENT_SCOPE)
endfunction()
