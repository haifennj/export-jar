package org.yanhuang.plugins.intellij.exportjar;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import org.jetbrains.annotations.NotNull;
import org.yanhuang.plugins.intellij.exportjar.ui.SettingDialog;
import org.yanhuang.plugins.intellij.exportjar.ui.UIFactory;

/**
 * main entrance for export jar
 */
public class ExportJarAction extends AnAction {

    @Override
    public void actionPerformed(@NotNull AnActionEvent event) {
        final SettingDialog setting = UIFactory.createSettingDialog(event.getDataContext());
        setting.show();
    }

}
