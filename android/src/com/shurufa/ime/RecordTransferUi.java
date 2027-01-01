package com.shurufa.ime;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.shurufa.ime.RecordArchive.*;

/** Only the unlocked records page can start a transfer. Leaving the app dismisses
 * sensitive prompts. The file picker receives no passphrase or decrypted records. */
final class RecordTransferUi {
    private static final ExecutorService WORK=Executors.newSingleThreadExecutor();
    private final SettingsActivity a;
    private final Context app;
    private final Pending pending;
    private PreludeUi ui;
    private volatile int generation;
    private boolean committing;

    // May survive a configuration change while the system picker is in front.
    // Never stored in the saved-state Bundle or preferences.
    static final class Pending {
        byte[] encrypted;
        Uri source;
    }

    RecordTransferUi(SettingsActivity host,Object retained) {
        a=host; app=a.getApplicationContext();
        pending=retained instanceof Pending ? (Pending)retained : new Pending();
    }
    Pending retained() { return pending; }
    boolean waiting() { return pending.source!=null; }
    void lock() { generation++; }
    void leave() { lock(); pending.source=null; pending.encrypted=null; }

    void bind(LinearLayout page,PreludeUi style) {
        ui=style;
        LinearLayout actions=new LinearLayout(a);
        actions.setPadding(0,ui.px(10),0,0);
        for (int i=0;i<2;i++) {
            final boolean export=i==0;
            TextView action=ui.pillButton(export ? I18n.t("导出记录") : I18n.t("导入记录"),2,new View.OnClickListener() {
                public void onClick(View v) {
                    if (!a.showingRecords() || committing) return;
                    if (!export) { picker(null); return; }
                    if (user().recordCount()==0 && user().wordCount()==0 && english().userWordCount()==0) {
                        a.toast(I18n.t("没有可以导出的记录"));
                        return;
                    }
                    new Form(null,null).show();
                }
            });
            action.setTag(export ? "records.export" : "records.import");
            action.setPadding(ui.px(6),ui.px(8),ui.px(6),ui.px(8));
            ui.fitLines(action,11,15,2);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-1,1);
            if (!export) lp.leftMargin=ui.px(10);
            actions.addView(action,lp);
        }
        page.addView(actions,new LinearLayout.LayoutParams(-1,-2));
        if (waiting()) page.post(new Runnable() { public void run() { resume(); } });
    }

    void resume() {
        if (!a.showingRecords() || !waiting()) return;
        Uri source=pending.source;
        pending.source=null;
        new Form(source,null).show();
    }

    private void picker(byte[] encrypted) {
        if (!a.showingRecords()) return;
        boolean export=encrypted!=null;
        Intent pick=new Intent(export ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType(export ? "application/octet-stream" : "*/*");
        if (export) {
            String date=new SimpleDateFormat("yyyyMMdd-HHmm",Locale.ROOT).format(new Date());
            pick.putExtra(Intent.EXTRA_TITLE,"Prelude-"+date+".plr");
        }
        pending.encrypted=encrypted;
        try { a.startActivityForResult(pick,export ? SettingsRequest.EXPORT : SettingsRequest.IMPORT); }
        catch (RuntimeException unavailable) {
            pending.encrypted=null;
            a.toast(I18n.t("手机未提供文件选择器"));
        }
    }

    boolean result(int request,int result,Intent data,boolean recordsPage) {
        if (request!=SettingsRequest.EXPORT && request!=SettingsRequest.IMPORT) return false;
        final byte[] sealed=pending.encrypted;
        pending.encrypted=null;
        if (result!=Activity.RESULT_OK || !recordsPage) return true;
        final Uri uri=data==null ? null : data.getData();
        if (!RecordDocuments.valid(uri)) {
            a.toast(I18n.t("操作失败，请检查文件和存储空间"));
            return true;
        }
        if (request==SettingsRequest.IMPORT) {
            pending.source=uri;
            resume();
        } else if (sealed==null) {
            a.toast(I18n.t("导出已中断，请重试"));
        } else {
            final Context context=app;
            WORK.execute(new Runnable() { public void run() {
                String message;
                try {
                    RecordDocuments.write(context.getContentResolver(),uri,sealed);
                    message=I18n.t("已导出加密备份");
                } catch (RecordDocuments.Busy unavailable) {
                    message=I18n.t("文件来源暂时无响应，请稍后重试");
                } catch (IOException | RuntimeException failed) {
                    message=I18n.t("操作失败，请检查文件和存储空间");
                }
                final String outcome=message;
                a.runOnUiThread(new Runnable() { public void run() {
                    Toast.makeText(context,outcome,Toast.LENGTH_SHORT).show();
                } });
            } });
        }
        return true;
    }

    private UserModel user() { return LocalRecords.userStore(app); }
    private EnglishEngine english() { return LocalRecords.englishStore(app); }

    private final class Form {
        final int ticket=generation;
        final Uri source;
        final RecordTransfer.Plan plan;
        final boolean exporting;
        final LinearLayout body=a.column();
        final TextView status=ui.label("",14,ui.dim,false);
        final CheckBox[] choices=new CheckBox[3];
        int available;
        EditText password,again;
        Dialog dialog;
        boolean busy;
        RecordArchive.Sealed cached;

        Form(Uri source,RecordTransfer.Plan plan) {
            this.source=source; this.plan=plan;
            exporting=source==null && plan==null;
        }

        private EditText passwordField(String hint,String tag) {
            final EditText field=ui.passwordField(hint);
            SettingsActivity.protectInput(field);
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            field.setTag(tag);
            field.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                public void onViewAttachedToWindow(View v) { }
                public void onViewDetachedFromWindow(View v) { field.getText().clear(); }
            });
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
            lp.topMargin=ui.px(8);
            body.addView(field,lp);
            return field;
        }

        private void sections() {
            String[] names={I18n.t("中文输入历史"),I18n.t("中文词"),I18n.t("英文词")};
            int[] totals=exporting ? new int[]{user().recordCount(),user().wordCount(),english().userWordCount()} : null;
            for (int i=0;i<3;i++) {
                int section=1<<i;
                int n=exporting ? totals[i] : plan.additions.count(section);
                int skipped=exporting ? 0 : plan.skipped(section);
                if (!exporting && n==0 && skipped==0) continue;
                CheckBox box=new CheckBox(a);
                choices[i]=box;
                box.setTag("records.section."+section);
                String number=exporting ? String.valueOf(n) : I18n.format("新增 %d，跳过 %d",n,skipped);
                box.setText(names[i]+"  ·  "+number);
                box.setTextSize(15);
                box.setTextColor(n==0 ? ui.dim : ui.text);
                box.setButtonTintList(ColorStateList.valueOf(n==0 ? ui.dim : ui.accent));
                box.setMinHeight(ui.px(46));
                box.setPadding(ui.px(8),ui.px(5),0,ui.px(5));
                box.setSaveEnabled(false);
                box.setEnabled(n>0);
                if (n>0) available|=section;
                // Word frequencies can immediately affect ranking. Require a separate choice on import.
                boolean own=a.recordLanguage().equals(section==ENGLISH ? "en" : "zh");
                box.setChecked(n>0 && own && (exporting || section==HISTORY));
                body.addView(box);
            }
            if (!exporting && plan.overLimit>0)
                body.addView(ui.label(I18n.format("容量不足，另有 %d 项已计入跳过数量。",plan.overLimit),14,ui.dim,false));
        }

        void show() {
            if (!a.showingRecords() || ticket!=generation) return;
            final String title,detail,submit;
            if (exporting) {
                title=I18n.t("导出记录");
                detail=I18n.t("导出所选类别的全部记录。请单独设置备份密码，忘记后无法恢复。");
                submit=I18n.t("选择保存位置");
            } else if (plan==null) {
                title=I18n.t("导入记录");
                detail=I18n.t("输入导出时设置的备份密码。预览后再决定导入哪些记录。");
                submit=I18n.t("预览");
            } else {
                title=I18n.t("确认导入");
                detail=I18n.t("保留本机记录，跳过重复项。导入的历史需重新授权训练。勾选的词及词频会参与预测。");
                submit=I18n.t("合并记录");
            }
            if (exporting || plan!=null) sections();
            if (plan==null) {
                password=passwordField(I18n.t("备份密码"),"records.password");
                if (exporting) {
                    password.setHint(I18n.t("备份密码（至少 8 个字符）"));
                    again=passwordField(I18n.t("再输一次"),"records.repeat");
                    password.setImeOptions(password.getImeOptions()|EditorInfo.IME_ACTION_NEXT);
                }
                EditText last=exporting ? again : password;
                last.setImeOptions(last.getImeOptions()|EditorInfo.IME_ACTION_DONE);
                last.setOnEditorActionListener(new TextView.OnEditorActionListener() {
                    public boolean onEditorAction(TextView v,int id,android.view.KeyEvent event) {
                        submit(); return true;
                    }
                });
            }
            status.setPadding(0,ui.px(8),0,0);
            status.setTag("records.status");
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            status.setVisibility(View.GONE);
            body.addView(status);
            boolean empty=plan!=null && plan.additions.sections()==0;
            if (empty) message(I18n.t("没有可以新增的记录"),false);
            PreludeUi.Btn cancel=new PreludeUi.Btn(empty ? I18n.t("完成") : I18n.t("取消"),0,null);
            PreludeUi.Btn confirm=new PreludeUi.Btn(submit,1,new Runnable() {
                public void run() { submit(); }
            },false);
            dialog=empty ? ui.dialog(title,detail,body,cancel) : ui.dialog(title,detail,body,cancel,confirm);
            dialog.show();
        }

        private void message(String text,boolean error) {
            status.setTextColor(error ? ui.danger : ui.dim);
            status.setText(text);
            status.setVisibility(View.VISIBLE);
            status.post(new Runnable() { public void run() {
                status.requestRectangleOnScreen(new android.graphics.Rect(0,0,status.getWidth(),status.getHeight()));
            } });
        }

        private char[] read(EditText input) {
            int size=input.length();
            if (size>2*MAX_PASSWORD) return new char[0];
            char[] result=new char[size];
            input.getText().getChars(0,size,result,0);
            return result;
        }

        private int selected() {
            int mask=0;
            for (int i=0;i<choices.length;i++)
                if (choices[i]!=null && choices[i].isChecked()) mask|=1<<i;
            return mask;
        }

        private boolean current() { return generation==ticket && a.showingRecords() && dialog.isShowing(); }

        private void submit() {
            if (busy || committing || !current()) return;
            final int sections=selected();
            if ((exporting || plan!=null) && sections==0) {
                message(I18n.t("请至少选择一类记录"),true); return;
            }
            if (plan!=null) { merge(sections); return; }
            final char[] secret=read(password);
            if (!RecordArchive.password(secret)) {
                Arrays.fill(secret,'\0');
                message(I18n.t("备份密码需 8 至 128 个字符，不能全为空格"),true); return;
            }
            if (exporting) {
                char[] confirmation=read(again);
                boolean equal=Arrays.equals(secret,confirmation);
                Arrays.fill(confirmation,'\0');
                if (!equal) {
                    Arrays.fill(secret,'\0');
                    again.getText().clear();
                    message(I18n.t("两次输入不一致"),true); return;
                }
                again.getText().clear();
            }
            password.getText().clear();
            setBusy(true);
            message(exporting ? I18n.t("正在加密") : I18n.t("正在读取备份"),false);
            WORK.execute(new Runnable() { public void run() {
                try {
                    if (generation!=ticket) return;
                    if (exporting) {
                        final byte[] encrypted=RecordTransfer.snapshot(user(),english(),sections).seal(secret);
                        a.runOnUiThread(new Runnable() { public void run() {
                            if (!current()) return;
                            dialog.dismiss();
                            picker(encrypted);
                        } });
                    } else {
                        if (cached==null) cached=RecordDocuments.read(app.getContentResolver(),source);
                        if (generation!=ticket) return;
                        final RecordTransfer.Plan preview=RecordTransfer.preview(user(),english(),cached.open(secret));
                        a.runOnUiThread(new Runnable() { public void run() {
                            if (!current()) return;
                            dialog.dismiss();
                            new Form(null,preview).show();
                        } });
                    }
                } catch (RecordDocuments.Busy timeout) {
                    failed(I18n.t("文件来源暂时无响应，请稍后重试"));
                } catch (RecordArchive.Limit limit) {
                    failed(I18n.t("备份过大，请分开导出各类记录"));
                } catch (GeneralSecurityException | Invalid | java.io.EOFException damaged) {
                    failed(exporting ? I18n.t("导出已中断，请重试") : I18n.t("备份密码错误或文件无效"));
                } catch (IOException | RuntimeException error) {
                    failed(I18n.t("操作失败，请检查文件和存储空间"));
                } finally { Arrays.fill(secret,'\0'); }
            } });
        }

        private void setBusy(boolean value) {
            busy=value;
            if (password!=null) password.setEnabled(!value);
            if (again!=null) again.setEnabled(!value);
            for (int i=0;i<choices.length;i++) if (choices[i]!=null)
                choices[i].setEnabled(!value && (available&(1<<i))!=0);
        }

        private void failed(final String error) {
            a.runOnUiThread(new Runnable() { public void run() {
                if (current()) { setBusy(false); message(error,true); }
            } });
        }

        private void merge(final int sections) {
            committing=true;
            dialog.dismiss();
            WORK.execute(new Runnable() { public void run() {
                String outcome;
                boolean success=false;
                try {
                    int n=LocalRecords.transfers(app).apply(user(),english(),plan,sections);
                    outcome=I18n.format("已导入 %d 项",n);
                    success=true;
                } catch (RecordTransfer.Changed changed) {
                    outcome=I18n.t("本机记录已有变化，请重新导入");
                } catch (IOException | RuntimeException error) {
                    outcome=I18n.t("操作失败，请检查文件和存储空间");
                }
                final String text=outcome;
                final boolean refresh=success;
                a.runOnUiThread(new Runnable() { public void run() {
                    committing=false;
                    if (!a.showingRecords() || ticket!=generation) return;
                    a.toast(text);
                    if (refresh) a.refreshRecords(sections);
                } });
            } });
        }
    }
}
