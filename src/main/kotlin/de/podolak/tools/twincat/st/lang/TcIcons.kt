package de.podolak.tools.twincat.st.lang

import com.intellij.openapi.util.IconLoader
import javax.swing.Icon

/**
 * Icon registry for TwinCAT 3.1 Structured Text files, POUs, project artifacts, and tool windows.
 */
object TcIcons {

    @JvmField
    val ST_FILE: Icon = IconLoader.getIcon("/icons/st_file.svg", TcIcons::class.java)

    @JvmField
    val TC_POU: Icon = IconLoader.getIcon("/icons/tc_pou.svg", TcIcons::class.java)

    @JvmField
    val TC_PRG: Icon = IconLoader.getIcon("/icons/tc_prg.svg", TcIcons::class.java)

    @JvmField
    val TC_FB: Icon = IconLoader.getIcon("/icons/tc_fb.svg", TcIcons::class.java)

    @JvmField
    val TC_FUN: Icon = IconLoader.getIcon("/icons/tc_fun.svg", TcIcons::class.java)

    @JvmField
    val TC_DUT: Icon = IconLoader.getIcon("/icons/tc_dut.svg", TcIcons::class.java)

    @JvmField
    val TC_GVL: Icon = IconLoader.getIcon("/icons/tc_gvl.svg", TcIcons::class.java)

    @JvmField
    val TC_PLCPROJ: Icon = IconLoader.getIcon("/icons/tc_plcproj.svg", TcIcons::class.java)

    @JvmField
    val TC_ADS_LOG: Icon = IconLoader.getIcon("/icons/tc_ads_log.svg", TcIcons::class.java)
}
