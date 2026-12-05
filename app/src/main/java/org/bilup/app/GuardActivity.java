package org.bilup.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.bilup.app.core.AppState;
import org.bilup.app.core.BilupLog;
import org.bilup.app.core.CrashLog;
import org.bilup.app.core.MemoryBudget;
import org.bilup.app.core.RecoveryPolicy;
import org.bilup.app.storage.ProjectStore;

import java.util.List;

/**
 * 守护页 / 首页。
 *
 * 它跑在 :main 进程里，**永远不碰 WebView**。
 * 这一点是整个稳定性方案的地基：编辑器进程连同渲染进程一起被 OOM 干掉时，
 * 这里还活着，于是用户看到的是"上次打开失败"这个界面，而不是应用凭空消失。
 *
 * 如果哪天有人往这个类里加了 WebView（哪怕只是一行 import 引起的类加载），
 * 守护进程就会跟着变重、变脆，这个设计就失效了。
 */
public class GuardActivity extends Activity {

    public static final String EXTRA_REASON = "bilup.reason";

    private static final int REQ_OPEN_DOCUMENT = 1001;
    private static final int BG = 0xFF0F1115;
    private static final int FG = 0xFFEDEDED;
    private static final int FG_DIM = 0xFF9AA0A6;
    private static final int ACCENT = 0xFFFF7A45;

    private TextView statusView;
    private TextView bannerView;
    private Button retryLiteButton;
    private LinearLayout listContainer;
    private Button continueButton;

    private String pendingLiteRetryId;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        refresh();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    // ------------------------------------------------------------ 界面

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, dp(32), pad, dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("Bilup");
        title.setTextColor(FG);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("手机版编辑器");
        sub.setTextColor(FG_DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setPadding(0, dp(2), 0, dp(20));
        root.addView(sub);

        bannerView = new TextView(this);
        bannerView.setTextColor(0xFFFFD8C7);
        bannerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        bannerView.setBackgroundColor(0xFF3A2118);
        bannerView.setPadding(dp(14), dp(12), dp(14), dp(12));
        bannerView.setVisibility(View.GONE);
        root.addView(bannerView, marginParams(0, 0, 0, dp(12)));

        retryLiteButton = makeButton("用精简模式重试", ACCENT);
        retryLiteButton.setVisibility(View.GONE);
        retryLiteButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (pendingLiteRetryId != null) {
                    ProjectStore.Project p = ProjectStore.find(GuardActivity.this, pendingLiteRetryId);
                    if (p != null) {
                        openProject(p, true);
                    } else {
                        toast("这个作品已经不在了");
                    }
                }
            }
        });
        root.addView(retryLiteButton, marginParams(0, 0, 0, dp(12)));

        Button open = makeButton("打开作品（.sb3）", 0xFF2A2F3A);
        open.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickProject();
            }
        });
        root.addView(open, marginParams(0, 0, 0, dp(10)));

        continueButton = makeButton("继续上次的作品", 0xFF2A2F3A);
        continueButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                String id = AppState.getString(GuardActivity.this, AppState.KEY_LAST_PROJECT_ID, null);
                ProjectStore.Project p = ProjectStore.find(GuardActivity.this, id);
                if (p == null) {
                    toast("没有可继续的作品");
                    return;
                }
                openProject(p, false);
            }
        });
        root.addView(continueButton, marginParams(0, 0, 0, dp(24)));

        statusView = new TextView(this);
        statusView.setTextColor(FG_DIM);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statusView.setVisibility(View.GONE);
        root.addView(statusView, marginParams(0, 0, 0, dp(16)));

        TextView recentLabel = new TextView(this);
        recentLabel.setText("最近");
        recentLabel.setTextColor(FG_DIM);
        recentLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        recentLabel.setPadding(0, 0, 0, dp(6));
        root.addView(recentLabel);

        listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(listContainer);

        setContentView(scroll);
    }

    private void refresh() {
        // 1) 上次崩溃提示
        String crashKind = AppState.getString(this, AppState.KEY_LAST_CRASH_KIND, null);
        String lastId = AppState.getString(this, AppState.KEY_LAST_PROJECT_ID, null);
        String lastTitle = lastId == null ? null
                : (ProjectStore.find(this, lastId) == null ? null : ProjectStore.find(this, lastId).title);

        if (crashKind != null) {
            int crashes = CrashLog.consecutiveCrashes(this);
            RecoveryPolicy.Level lv = RecoveryPolicy.decide(crashes, 0);
            String text = RecoveryPolicy.explain(lv, lastTitle);
            if (TextUtils.isEmpty(text)) {
                // 计数已经衰减过（说明距上次崩溃超过 24 小时），别把用户吓着
                text = "上次编辑器异常退出（作品已自动保存到最后一次编辑）。";
            }
            bannerView.setText(text + "\n（作品已自动保存到最后一次编辑）");
            bannerView.setVisibility(View.VISIBLE);
            pendingLiteRetryId = lastId;
            retryLiteButton.setVisibility(lastId == null ? View.GONE : View.VISIBLE);
        } else {
            bannerView.setVisibility(View.GONE);
            retryLiteButton.setVisibility(View.GONE);
            pendingLiteRetryId = null;
        }

        // 2) 最近作品
        listContainer.removeAllViews();
        List<ProjectStore.Project> projects = ProjectStore.list(this);
        if (projects.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有作品。点上面的按钮导入一个 .sb3 文件。");
            empty.setTextColor(FG_DIM);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            listContainer.addView(empty);
        } else {
            int max = Math.min(projects.size(), 6);
            for (int i = 0; i < max; i++) {
                listContainer.addView(projectRow(projects.get(i)));
            }
        }

        continueButton.setEnabled(lastId != null && ProjectStore.find(this, lastId) != null);
        continueButton.setAlpha(continueButton.isEnabled() ? 1f : 0.5f);
    }

    private View projectRow(final ProjectStore.Project p) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(14), dp(12), dp(14), dp(12));
        row.setBackgroundColor(0xFF1A1E26);
        row.setClickable(true);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openProject(p, false);
            }
        });

        TextView t = new TextView(this);
        t.setText(TextUtils.isEmpty(p.title) ? "未命名作品" : p.title);
        t.setTextColor(FG);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        row.addView(t);

        TextView meta = new TextView(this);
        meta.setText(p.assetCount + " 个素材 · 预计占用 " + p.estPeakMb() + "MB · "
                + CrashLog.timestamp(p.updatedAt));
        meta.setTextColor(FG_DIM);
        meta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        meta.setPadding(0, dp(3), 0, 0);
        row.addView(meta);

        LinearLayout.LayoutParams lp = marginParams(0, 0, 0, dp(8));
        row.setLayoutParams(lp);
        return row;
    }

    // ------------------------------------------------------------ 导入 / 打开

    private void pickProject() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, REQ_OPEN_DOCUMENT);
        } catch (Throwable t) {
            toast("没有可用的文件选择器");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_OPEN_DOCUMENT) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                importAndOpen(data.getData());
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void importAndOpen(final Uri uri) {
        final String name = queryDisplayName(uri);
        final android.content.Context appCtx = getApplicationContext();
        showStatus("正在导入…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    ProjectStore.Project p = ProjectStore.importSb3(
                            appCtx, uri, name,
                            new ProjectStore.Progress() {
                                @Override
                                public void onStage(String stage, int done, int total) {
                                    final String msg = "正在解压 " + done + "/" + total;
                                    runOnUiThread(new Runnable() {
                                        @Override
                                        public void run() {
                                            showStatus(msg);
                                        }
                                    });
                                }
                            });
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            hideStatus();
                            refresh();
                            openProject(p, false);
                        }
                    });
                } catch (final Throwable t) {
                    BilupLog.e("Guard", "import failed", t);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            hideStatus();
                            new AlertDialog.Builder(GuardActivity.this)
                                    .setTitle("导入失败")
                                    .setMessage(t.getMessage() == null ? "无法读取该文件" : t.getMessage())
                                    .setPositiveButton("知道了", null)
                                    .show();
                        }
                    });
                }
            }
        }, "bilup-import").start();
    }

    private void openProject(ProjectStore.Project p, boolean forceLite) {
        int crashes = CrashLog.consecutiveCrashes(this);
        double pressure = MemoryBudget.pressure(this, p.estPeakBytes);
        RecoveryPolicy.Level level = RecoveryPolicy.decide(crashes, pressure);
        if (forceLite && level == RecoveryPolicy.Level.NORMAL) {
            level = RecoveryPolicy.Level.LITE;
        }

        if (level == RecoveryPolicy.Level.REFUSE) {
            showRefuse(p);
            return;
        }

        if (level != RecoveryPolicy.Level.NORMAL) {
            String msg = RecoveryPolicy.explain(level, p.title);
            if (!msg.isEmpty()) {
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            }
        }

        Intent i = new Intent(this, EditorActivity.class);
        i.putExtra(EditorActivity.EXTRA_PROJECT, p.id);
        i.putExtra(EditorActivity.EXTRA_LEVEL, RecoveryPolicy.param(level));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (Throwable t) {
            toast("无法打开编辑器：" + t.getMessage());
        }
    }

    /**
     * 预检判定"大概率打不开"时的出口。
     *
     * 这一步是整个方案最有价值的地方：用户得到的是一句能理解的话 +
     * 一个"仍然尝试"的选项，而不是点一下就闪退。
     */
    private void showRefuse(final ProjectStore.Project p) {
        new AlertDialog.Builder(this)
                .setTitle("这个作品可能打不开")
                .setMessage(RecoveryPolicy.explain(RecoveryPolicy.Level.REFUSE, p.title)
                        + "\n\n预计需要内存约 " + p.estPeakMb() + "MB，"
                        + "本机可用预算约 " + MemoryBudget.sessionBudgetMb(this) + "MB。")
                .setPositiveButton("仍然尝试", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Intent i = new Intent(GuardActivity.this, EditorActivity.class);
                        i.putExtra(EditorActivity.EXTRA_PROJECT, p.id);
                        i.putExtra(EditorActivity.EXTRA_LEVEL,
                                RecoveryPolicy.param(RecoveryPolicy.Level.SAFE));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                    }
                })
                .setNegativeButton("算了", null)
                .show();
    }

    private void handleIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String reason = intent.getStringExtra(EXTRA_REASON);
        if (reason != null) {
            BilupLog.i("Guard", "returned from editor: " + reason);
        }
        if (Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            importAndOpen(intent.getData());
        }
    }

    // ------------------------------------------------------------ 工具

    private void showStatus(String s) {
        statusView.setText(s);
        statusView.setVisibility(View.VISIBLE);
    }

    private void hideStatus() {
        statusView.setVisibility(View.GONE);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private String queryDisplayName(Uri uri) {
        Cursor c = null;
        try {
            c = getContentResolver().query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) {
                        return n;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) {
                c.close();
            }
        }
        String last = uri.getLastPathSegment();
        return last == null ? "未命名作品" : last;
    }

    private Button makeButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(FG);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setBackgroundTintList(ColorStateList.valueOf(color));
        b.setMinHeight(dp(48));
        b.setGravity(Gravity.CENTER);
        return b;
    }

    private LinearLayout.LayoutParams marginParams(int l, int t, int r, int btm) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, btm);
        return lp;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
