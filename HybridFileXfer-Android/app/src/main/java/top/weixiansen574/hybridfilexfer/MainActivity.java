package top.weixiansen574.hybridfilexfer;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import java.io.IOException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;

import top.weixiansen574.hybridfilexfer.core.DiscoveredServer;
import top.weixiansen574.hybridfilexfer.core.DiscoveryClient;
import top.weixiansen574.hybridfilexfer.core.DiscoveryServer;

import rikka.shizuku.Shizuku;
import top.weixiansen574.async.BackstageTask;
import top.weixiansen574.hybridfilexfer.aidl.IIOService;
import top.weixiansen574.hybridfilexfer.clipsync.ClipHistory;
import top.weixiansen574.hybridfilexfer.clipsync.ClipSyncService;
import top.weixiansen574.hybridfilexfer.clipsync.HistoryActivity;
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface;
import top.weixiansen574.hybridfilexfer.droidcore.HFXServer;
import top.weixiansen574.hybridfilexfer.droidcore.StartServerTask;
import top.weixiansen574.hybridfilexfer.droidcore.callback.StartServerCallback;
import top.weixiansen574.hybridfilexfer.listadapter.NetCardsAdapter;

public class MainActivity extends AppCompatActivity implements View.OnClickListener, ServiceConnection {
    public static final int REQUEST_CODE_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION = 1;
    public static final int REQUEST_CODE_TRANSFER = 2;
    public static final int RESULT_CODE_SERVER_DISCONNECT = 1;
    private NetCardsAdapter netCardsAdapter;
    private Spinner spinnerMode;
    Button startServerBtn;
    Button toTransfer;
    Context context;
    private boolean isShizuku = false;
    private HFXServer server;
    private DiscoveryServer discoveryServer;
    private Config config;
    private Switch clipSyncSwitch;
    private TextView clipSyncStatus;
    private Button clipHistoryBtn;
    private EditText etClipPeerIp;
    private Button btnClipAddPeer;
    private TextView tvClipPeers;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        context = this;
        config = Config.getInstance(context);
        startServerBtn = findViewById(R.id.start_server);
        startServerBtn.setOnClickListener(this);
        toTransfer = findViewById(R.id.to_transfer);
        toTransfer.setOnClickListener(this);
        spinnerMode = findViewById(R.id.spinner_mode);
        findViewById(R.id.refresh).setOnClickListener(this);

        RecyclerView recyclerView = findViewById(R.id.rec_view_net_cards);
        LinearLayoutManager layoutManager = new LinearLayoutManager(this);
        layoutManager.setOrientation(RecyclerView.VERTICAL);
        recyclerView.setLayoutManager(layoutManager);

        try {
            netCardsAdapter = new NetCardsAdapter(this);
            recyclerView.setAdapter(netCardsAdapter);
        } catch (IOException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_SHORT).show();
            startServerBtn.setEnabled(false);
        }

        spinnerMode.setSelection(config.getMode());

        spinnerMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                config.setMode(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {

            }
        });

        // 剪贴板同步（并入自 ClipSync）：开关 + 历史入口 + 状态显示
        clipSyncSwitch = findViewById(R.id.switch_clip_sync);
        clipSyncStatus = findViewById(R.id.tv_clip_status);
        clipHistoryBtn = findViewById(R.id.btn_clip_history);
        clipSyncSwitch.setChecked(isClipSyncEnabled());
        clipSyncSwitch.setOnCheckedChangeListener((buttonView, isChecked) -> {
            getSharedPreferences(ClipSyncService.PREFS, MODE_PRIVATE)
                    .edit().putBoolean(ClipSyncService.PREF_ENABLED, isChecked).apply();
            if (isChecked) {
                startClipSyncService();
            } else {
                stopService(new Intent(context, ClipSyncService.class)
                        .setAction(ClipSyncService.ACTION_STOP));
                clipSyncStatus.setText(R.string.clip_sync_desc);
            }
        });
        clipHistoryBtn.setOnClickListener(v ->
                startActivity(new Intent(context, HistoryActivity.class)));

        // v2：连接另一台手机（手机 ↔ 手机同步）
        etClipPeerIp = findViewById(R.id.et_clip_peer_ip);
        btnClipAddPeer = findViewById(R.id.btn_clip_add_peer);
        tvClipPeers = findViewById(R.id.tv_clip_peers);
        btnClipAddPeer.setOnClickListener(v -> addPeer());
        tvClipPeers.setOnClickListener(v -> showPeerManager());
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 开关处于开启状态时确保服务在跑（App 被系统回收后回到前台也能自动恢复）
        if (isClipSyncEnabled()) {
            startClipSyncService();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        uiHandler.post(clipStatusUpdater);
    }

    @Override
    protected void onPause() {
        super.onPause();
        uiHandler.removeCallbacks(clipStatusUpdater);
    }

    @Override
    public void onClick(View v) {
        int id = v.getId();
        if (id == R.id.start_server) {
            if (server == null) {
                startServer();
            } else {
                disconnect(true);
            }
        } else if (id == R.id.to_transfer) {
            startActivityForResult(new Intent(context, TransferActivity.class), REQUEST_CODE_TRANSFER);
        } else if (id == R.id.refresh) {
            if (server == null) {
                try {
                    netCardsAdapter.reload();
                } catch (SocketException | UnknownHostException e) {
                    Toast.makeText(context, e.getMessage(), Toast.LENGTH_SHORT).show();
                }
            } else {
                Toast.makeText(context, R.string.qing_xian_ting_zhi_fu_wu_duan, Toast.LENGTH_SHORT).show();
            }
        }
    }

    public void startServer() {
        if (checkPermissionOrRequest()) {
            Toast.makeText(context, R.string.xu_yao_wen_jian_du_xie_quan_xian, Toast.LENGTH_LONG).show();
            return;
        }
        List<ServerNetInterface> selectedInterfaces = netCardsAdapter.getSelectedInterfaces();
        if (selectedInterfaces == null) {
            return;
        }
        if (selectedInterfaces.isEmpty()) {
            Toast.makeText(context, R.string.mei_you_wang_ka_xuan_ze, Toast.LENGTH_SHORT).show();
            return;
        }
        long availableMemoryMB = getAvailableMemoryMB();
        if (config.getLocalBufferCount() > availableMemoryMB) {
            Toast.makeText(context, R.string.shou_ji_ke_yong_nei_cun_bu_zu, Toast.LENGTH_SHORT).show();
            return;
        }

        if (spinnerMode.getSelectedItemPosition() == 0) {
            isShizuku = false;
        } else {
            if (checkShizukuOrReq(spinnerMode.getSelectedItemPosition())) {
                return;
            }
            isShizuku = true;
        }
        bindAndStartService();
    }

    private void bindAndStartService() {
        netCardsAdapter.setEnableModify(false);
        startServerBtn.setEnabled(false);
        startServerBtn.setText(R.string.ting_zhi_fu_wu);
        if (isShizuku) {
            Shizuku.bindUserService(IOService.getUserServiceArgs(context), this);
        } else {
            Intent intent = new Intent(context, IOService.class);
            bindService(intent, this, Service.BIND_AUTO_CREATE);
        }
    }

    private void unbindService() {
        if (isShizuku) {
            Shizuku.unbindUserService(IOService.getUserServiceArgs(context), this, true);
        } else {
            unbindService(this);
        }
    }

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        IIOService iioService = IIOService.Stub.asInterface(service);
        server = new HFXServer(iioService);
        discoveryServer = new DiscoveryServer(Build.MODEL, "android", config.getServerPort());
        try {
            discoveryServer.start();
        } catch (Exception e) {
            Toast.makeText(context, "Discovery failed: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
        StartServerCallback callback = new StartServerCallback() {
            @Override
            public void onBindFailed(int port) {
                Toast.makeText(context, getString(R.string.service_start_failed, port), Toast.LENGTH_SHORT).show();
                netCardsAdapter.setEnableModify(true);
                startServerBtn.setEnabled(true);
                startServerBtn.setText(R.string.qi_dong_fu_wu_qi_bing_deng_dai_lian_jie);
                server = null;
            }

            @Override
            public void onStatedServer() {
                startServerBtn.setEnabled(true);
                Toast.makeText(context, R.string.fu_wu_yi_qi_dong, Toast.LENGTH_SHORT).show();
                for (ServerNetInterface selectedInterface : netCardsAdapter.getSelectedInterfaces()) {
                    netCardsAdapter.changeItemState(selectedInterface.name, getString(R.string.deng_dai_lian_jie));
                }
            }

            @Override
            public void onAccepted(String name) {
                netCardsAdapter.changeItemState(name, getString(R.string.yi_lian_jie));
            }

            @Override
            public void onAcceptFailed(String name) {
                netCardsAdapter.changeItemState(name, getString(R.string.lian_jie_shi_bai));
            }

            @Override
            public void onPcOOM() {
                Toast.makeText(context, R.string.dui_fang_nei_cun_bu_zu, Toast.LENGTH_LONG).show();
                changeToStartState();
            }

            @Override
            public void onMeOOM(int created, int localBufferCount) {
                Toast.makeText(context, getString(R.string.buffer_block_creation_failed_toast,
                        created, localBufferCount), Toast.LENGTH_LONG).show();
                changeToStartState();
            }

            @Override
            public void onConnectSuccess(int connectedCount, int failedCount) {
                toTransfer.setEnabled(true);
                //设置静态实例，使得传输Activity能使用
                HFXServer.instance = server;
                // 电脑已连上：若剪贴板同步开关是开的，立即通知电脑连接 5940
                if (ClipSyncService.isRunningInstance) {
                    HFXServer.notifyClipSyncState(true);
                }
                //TODO 国际化
                startServerBtn.setText(R.string.duan_kai_lian_jie);
                if (failedCount > 0) {
                    Toast.makeText(context,
                            getString(R.string.connect_partial_server_summary, connectedCount, failedCount),
                            Toast.LENGTH_LONG).show();
                }
            }

            @Override
            public void onError(Throwable th) {
                Toast.makeText(context, R.string.fu_wu_yi_ting_zhi, Toast.LENGTH_SHORT).show();
                changeToStartState();
            }
        };
        new StartServerTask(callback,server,config.getServerPort(), netCardsAdapter.getSelectedInterfaces(),
                config.getLocalBufferCount(), config.getRemoteBufferCount()).execute();
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        if (discoveryServer != null) { discoveryServer.stop(); discoveryServer = null; }
        System.out.println("onServiceDisconnected");
    }

    private boolean checkPermissionOrRequest() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // 检查是否有所有文件访问权限
            if (Environment.isExternalStorageManager()) {
                // 已经获得文件访问权限
                return false;
            } else {
                // 请求文件访问权限
                Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                //添加包名，不然要在设置中翻列表
                intent.setData(Uri.parse("package:" + context.getPackageName()));
                startActivityForResult(intent, REQUEST_CODE_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                return true;
            }
        } else {
            // 检查是否有存储权限
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                // 已经获得存储权限
                return false;
            } else {
                // 请求存储权限
                ActivityCompat.requestPermissions(this, new String[]{
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        Manifest.permission.READ_EXTERNAL_STORAGE}, 0);
                return true;
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_CODE_TRANSFER) {
            if (resultCode == RESULT_CODE_SERVER_DISCONNECT) {
                disconnect(false);
            }
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main_menu, menu);
        return super.onCreateOptionsMenu(menu);
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int itemId = item.getItemId();
        if (itemId == R.id.github) {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setData(Uri.parse("https://github.com/weixiansen574/HybridFileXfer"));
            startActivity(intent);
            return true;
        } else if (itemId == R.id.update) {
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setData(Uri.parse("https://github.com/weixiansen574/HybridFileXfer/releases"));
            startActivity(intent);
            return true;
        } else if (itemId == R.id.open_wifi_p2p_settings) {
            try {
                Intent intent = new Intent();
                intent.setClassName("com.android.settings", "com.android.settings.Settings$WifiP2pSettingsActivity");
                startActivity(intent);
            } catch (android.content.ActivityNotFoundException e) {
                Toast.makeText(context, e.getMessage(), Toast.LENGTH_SHORT).show();
            }
            return true;
        } else if (itemId == R.id.buffer_count) {
            View view = View.inflate(context, R.layout.dialog_buffer_settings, null);
            EditText editLocalCount = view.findViewById(R.id.edit_local_buffer_count);
            EditText editRemoteCount = view.findViewById(R.id.edit_remote_buffer_count);
            editLocalCount.setText(String.valueOf(config.getLocalBufferCount()));
            editRemoteCount.setText(String.valueOf(config.getRemoteBufferCount()));
            editLocalCount.setHint(getString(R.string.dang_qian_zui_gao_ke_she_zhi,getAvailableMemoryMB()));

            AlertDialog dialog = new AlertDialog.Builder(context)
                    .setTitle(R.string.she_zhi_huan_chong_qu_kuai_shu)
                    .setView(view)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.ok, null)
                    .create();

            dialog.setOnShowListener(dialogInterface -> {
                Button positiveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
                positiveButton.setOnClickListener(v -> {
                    String localCountStr = editLocalCount.getText().toString();
                    String remoteCountStr = editRemoteCount.getText().toString();

                    // 清除之前的错误提示
                    editLocalCount.setError(null);
                    editRemoteCount.setError(null);

                    // 校验是否为空
                    if (localCountStr.isEmpty()) {
                        editLocalCount.setError(getString(R.string.huan_chong_qu_kuai_shu_bu_neng_wei_kong));
                        return;
                    }
                    if (remoteCountStr.isEmpty()) {
                        editRemoteCount.setError(getString(R.string.huan_chong_qu_kuai_shu_bu_neng_wei_kong));
                        return;
                    }

                    int localCount = Integer.parseInt(localCountStr);
                    int remoteCount = Integer.parseInt(remoteCountStr);

                    // 校验是否大于 16
                    if (localCount <= 16) {
                        editLocalCount.setError(getString(R.string.zui_xiao_ke_she_zhi_16));
                        return;
                    }
                    if (remoteCount <= 16) {
                        editRemoteCount.setError(getString(R.string.zui_xiao_ke_she_zhi_16));
                        return;
                    }

                    config.setLocalBufferCount(localCount);
                    config.setRemoteBufferCount(remoteCount);
                    dialog.dismiss();
                });
            });

            dialog.show();
        } else if (itemId == R.id.client) {
            startClient();
        }

        return super.onOptionsItemSelected(item);
    }

    private void startClient() {
        //客户端一样要申请存储权限
        if (checkPermissionOrRequest()) {
            return;
        }
        View view = View.inflate(context, R.layout.dialog_connect_server, null);
        EditText editIp = view.findViewById(R.id.edit_server_controller_ip);
        editIp.setText(config.getConnectServerControllerIp());
        EditText editMainDir = view.findViewById(R.id.edit_home_dir);
        editMainDir.setText(Environment.getExternalStorageDirectory().getAbsolutePath());
        Spinner spinner = view.findViewById(R.id.spinner_mode);
        spinner.setSelection(config.getClientIOMode());
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setView(view)
                .setTitle(R.string.connect_to_server)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, null)
                .show();

        Button btnAutoSearch = dialog.findViewById(R.id.btn_auto_search);
        if (btnAutoSearch != null) {
            btnAutoSearch.setOnClickListener(v -> {
                btnAutoSearch.setEnabled(false);
                btnAutoSearch.setText(R.string.searching);
                new Thread(() -> {
                    try {
                        List<DiscoveredServer> servers = DiscoveryClient.discover(2500);
                        runOnUiThread(() -> {
                            if (servers.isEmpty()) {
                                Toast.makeText(context, R.string.no_device_found, Toast.LENGTH_SHORT).show();
                            } else if (servers.size() == 1) {
                                editIp.setText(servers.get(0).ips.get(0));
                                Toast.makeText(context, servers.get(0).toString(), Toast.LENGTH_SHORT).show();
                            } else {
                                String[] items = new String[servers.size()];
                                for (int i = 0; i < servers.size(); i++) {
                                    items[i] = "[" + (i + 1) + "] " + servers.get(i).toString();
                                }
                                new AlertDialog.Builder(context)
                                        .setTitle(R.string.select_device)
                                        .setItems(items, (d, which) -> {
                                            editIp.setText(servers.get(which).ips.get(0));
                                        })
                                        .show();
                            }
                            btnAutoSearch.setEnabled(true);
                            btnAutoSearch.setText(R.string.auto_search);
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> {
                            Toast.makeText(context, e.getMessage(), Toast.LENGTH_SHORT).show();
                            btnAutoSearch.setEnabled(true);
                            btnAutoSearch.setText(R.string.auto_search);
                        });
                    }
                }).start();
            });
        }

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            String ip = editIp.getText().toString();
            if (TextUtils.isEmpty(ip)) {
                editIp.setError(getString(R.string.please_enter_the_server_ip));
                return;
            }
            if (TextUtils.isEmpty(editMainDir.getText())) {
                editMainDir.setError(getString(R.string.please_enter_the_home_dir));
                return;
            }
            int mode = spinner.getSelectedItemPosition();
            if (mode != 0) {
                if (checkShizukuOrReq(mode)) {
                    return;
                }
            }
            config.setConnectServerControllerIp(ip);
            config.setClientIOMode(mode);
            Intent intent = new Intent(context, ClientActivity.class);
            intent.putExtra("io_mode", spinner.getSelectedItemPosition());
            intent.putExtra("controller_ip", ip);
            intent.putExtra("home_dir", editMainDir.getText().toString());
            startActivity(intent);
            dialog.dismiss();
        });
    }

    public boolean checkShizukuOrReq(int mode) {
        if (!Shizuku.pingBinder()) {
            showInstallShizukuDialog(context);
            return true;
        } else {
            if (Shizuku.checkSelfPermission() != 0) {
                Toast.makeText(context, R.string.wei_shou_quan_sui_ti_shi, Toast.LENGTH_SHORT).show();
                Shizuku.requestPermission(1);
                return true;
            }
        }
        System.out.println("Shizuku UID:" + Shizuku.getUid());
        if (mode == 1) {
            if (Shizuku.getUid() != 0) {
                new AlertDialog.Builder(context)
                        .setTitle(R.string.shizuku_startup_method_are_inconsistent_title)
                        .setMessage(R.string.shizuku_startup_method_are_inconsistent_message_root)
                        .setPositiveButton(R.string.ok, null)
                        .show();
                return true;
            }
        } else if (mode == 2) {
            if (Shizuku.getUid() != 2000) {
                new AlertDialog.Builder(context)
                        .setTitle(R.string.shizuku_startup_method_are_inconsistent_title)
                        .setMessage(R.string.shizuku_startup_method_are_inconsistent_message_adb)
                        .setPositiveButton(R.string.ok, null)
                        .show();
                return true;
            }
        }
        return false;
    }

    public void showInstallShizukuDialog(Context context) {
        // 创建对话框
        new AlertDialog.Builder(context)
                .setTitle(R.string.shizuku_not_running)
                .setMessage(R.string.shizuku_not_running_message)
                .setPositiveButton(R.string.open_shizuku, (dialog, which) -> {
                    try {
                        Intent intent = context.getPackageManager().getLaunchIntentForPackage("moe.shizuku.privileged.api");
                        context.startActivity(intent);
                    } catch (Exception e) {
                        Toast.makeText(context, R.string.please_install_shizuku, Toast.LENGTH_SHORT).show();
                        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/"));
                        context.startActivity(intent);
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void changeToStartState() {
        if (discoveryServer != null) { discoveryServer.stop(); discoveryServer = null; }
        netCardsAdapter.setEnableModify(true);
        startServerBtn.setEnabled(true);
        startServerBtn.setText(R.string.qi_dong_fu_wu_qi_bing_deng_dai_lian_jie);
        server = null;
        unbindService();
    }

    /** 剪贴板同步开关是否打开（默认开启；关闭后复制内容不会同步到电脑） */
    private boolean isClipSyncEnabled() {
        return getSharedPreferences(ClipSyncService.PREFS, MODE_PRIVATE)
                .getBoolean(ClipSyncService.PREF_ENABLED, true);
    }

    /** 启动剪贴板同步前台服务（已在运行则跳过） */
    private void startClipSyncService() {
        if (ClipSyncService.isRunningInstance) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, 3);
        }
        Intent intent = new Intent(context, ClipSyncService.class);
        intent.setAction(ClipSyncService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context, intent);
        } else {
            context.startService(intent);
        }
    }

    /** 每秒刷新剪贴板同步状态与历史条数 */
    private final Runnable clipStatusUpdater = new Runnable() {
        @Override
        public void run() {
            if (clipSyncStatus != null) {
                clipSyncStatus.setText(ClipSyncService.isRunningInstance
                        ? ClipSyncService.statusText
                        : getString(R.string.clip_sync_desc));
            }
            if (clipHistoryBtn != null) {
                int n = ClipHistory.count();
                clipHistoryBtn.setText(n > 0
                        ? getString(R.string.clip_history) + " (" + n + ")"
                        : getString(R.string.clip_history));
            }
            if (tvClipPeers != null) {
                java.util.List<String> connected = ClipSyncService.getConnectedPeers();
                java.util.List<String> saved = ClipSyncService.getSavedPeers();
                if (!connected.isEmpty()) {
                    tvClipPeers.setText(getString(R.string.clip_peer_connected,
                            android.text.TextUtils.join(", ", connected)));
                } else if (!saved.isEmpty()) {
                    tvClipPeers.setText(getString(R.string.clip_peer_saved,
                            android.text.TextUtils.join(", ", saved)));
                } else {
                    tvClipPeers.setText(getString(R.string.clip_peer_none));
                }
            }
            uiHandler.postDelayed(this, 1000);
        }
    };

    /** 添加一台对端设备（另一台手机，或支持 CLIPSYNC 协议的设备） */
    private void addPeer() {
        String ip = etClipPeerIp.getText().toString().trim();
        if (ip.isEmpty()) {
            Toast.makeText(context, R.string.clip_peer_ip_hint, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ClipSyncService.isRunningInstance) {
            startClipSyncService();
            // 服务实例异步就绪，稍等片刻再发起连接
            uiHandler.postDelayed(() -> ClipSyncService.addPeer(ip), 800);
        } else {
            ClipSyncService.addPeer(ip);
        }
        etClipPeerIp.setText("");
        Toast.makeText(context, getString(R.string.clip_peer_added, ip), Toast.LENGTH_SHORT).show();
    }

    /** 管理已保存的对端设备（勾选删除） */
    private void showPeerManager() {
        java.util.List<String> saved = ClipSyncService.getSavedPeers();
        if (saved.isEmpty()) {
            Toast.makeText(context, R.string.clip_peer_none, Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<String> connected = ClipSyncService.getConnectedPeers();
        String[] items = new String[saved.size()];
        boolean[] checked = new boolean[saved.size()];
        for (int i = 0; i < saved.size(); i++) {
            String ip = saved.get(i);
            boolean on = false;
            for (String c : connected) {
                if (c.endsWith("(" + ip + ")")) {
                    on = true;
                    break;
                }
            }
            items[i] = ip + (on ? "（已连接）" : "（未连接）");
        }
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.clip_peer_manager)
                .setMultiChoiceItems(items, checked, null)
                .setPositiveButton(R.string.clip_peer_delete_selected, (d, w) -> {
                    for (int i = 0; i < checked.length; i++) {
                        if (checked[i]) {
                            ClipSyncService.removePeer(saved.get(i));
                        }
                    }
                })
                .setNegativeButton(R.string.clip_peer_close, null)
                .show();
    }

    private void disconnect(boolean toast) {
        startServerBtn.setEnabled(false);
        if (discoveryServer != null) { discoveryServer.stop(); discoveryServer = null; }
        if (HFXServer.instance == null) {
            server.closeServerSocket();
        } else {
            server.disconnect(new BackstageTask.BaseEventHandler() {
                @Override
                public void onComplete() {
                    if (toast) {
                        Toast.makeText(context, R.string.fu_wu_yi_guan_bi, Toast.LENGTH_SHORT).show();
                    }
                    unbindService();
                    netCardsAdapter.setEnableModify(true);
                    toTransfer.setEnabled(false);
                    startServerBtn.setText(R.string.qi_dong_fu_wu_qi_bing_deng_dai_lian_jie);
                    startServerBtn.setEnabled(true);
                    HFXServer.instance = null;
                    server = null;
                }
            });
        }
    }

    private long getAvailableMemoryMB() {
        ActivityManager activityManager = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memoryInfo = new ActivityManager.MemoryInfo();
        activityManager.getMemoryInfo(memoryInfo);

        long totalMemory = memoryInfo.totalMem;

        long availableMemory = memoryInfo.availMem;

        long totalMemoryMB = totalMemory / (1024 * 1024);
        long availableMemoryMB = availableMemory / (1024 * 1024);

        return (long) (availableMemoryMB - (totalMemoryMB * 0.05));
    }

    @Override
    protected void onDestroy() {
        if (HFXServer.instance != null) {
            HFXServer.instance.disconnect(new BackstageTask.BaseEventHandler() {
            });
        }
        super.onDestroy();
    }
}