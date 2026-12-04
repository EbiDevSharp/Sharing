package com.ammar.sharing.activities.StreamingActivity;

import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.Nullable;

import com.ammar.sharing.R;
import com.ammar.sharing.common.Data;
import com.ammar.sharing.common.utils.Utils;
import com.ammar.sharing.custom.ui.DefaultActivity;
import com.ammar.sharing.models.User;
import com.ammar.sharing.network.webrtc.CustomPeerConnectionObserver;
import com.ammar.sharing.network.webrtc.CustomSDPObserver;
import com.ammar.sharing.network.websocket.sessions.WebRTCSignallingSession;

import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.DefaultVideoDecoderFactory;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RendererCommon;
import org.webrtc.RtpTransceiver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoTrack;

import java.util.Collections;

/**
 * Full-screen WebRTC receiver on Android APK for watching live screen/camera streams
 * broadcast from a PC or browser client ("webrtc-browser-offer").
 */
public class ReceiveStreamActivity extends DefaultActivity {
    private static final String TAG = "ReceiveStream";

    private EglBase eglBase;
    private PeerConnectionFactory factory;
    private PeerConnection peerConnection;
    private SurfaceViewRenderer remoteRenderer;
    private TextView statusTV;
    @Nullable private User activeSender;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        remoteRenderer = new SurfaceViewRenderer(this);
        root.addView(remoteRenderer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(0x99000000);
        int pad = (int) Utils.dpToPx(12);
        topBar.setPadding(pad, pad + (int) Utils.dpToPx(18), pad, pad);

        Button backBtn = new Button(this);
        backBtn.setText(R.string.back);
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn);

        statusTV = new TextView(this);
        statusTV.setTextColor(Color.WHITE);
        statusTV.setTextSize(14);
        statusTV.setPadding(pad, 0, pad, 0);
        statusTV.setText(R.string.waiting_for_pc_stream);
        topBar.addView(statusTV, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP));

        setContentView(root);
        initWebRTC();
        observeSignalling();
    }

    private void initWebRTC() {
        eglBase = EglBase.create();
        remoteRenderer.init(eglBase.getEglBaseContext(), null);
        remoteRenderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT);
        remoteRenderer.setEnableHardwareScaler(true);

        PeerConnectionFactory.InitializationOptions initOptions =
                PeerConnectionFactory.InitializationOptions.builder(getApplicationContext())
                        .createInitializationOptions();
        PeerConnectionFactory.initialize(initOptions);

        factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(new DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true))
                .setVideoDecoderFactory(new DefaultVideoDecoderFactory(eglBase.getEglBaseContext()))
                .createPeerConnectionFactory();
    }

    private void observeSignalling() {
        Data.browserStreamOffer.observe(this, holder -> {
            if (holder == null) return;
            handleBrowserOffer(holder.t1, holder.t2);
        });

        Data.browserStreamIce.observe(this, holder -> {
            if (holder == null || peerConnection == null) return;
            JSONObject obj = holder.t2;
            String candidate = obj.optString("candidate", "");
            String sdpMid = obj.optString("sdpMid", "");
            int sdpMLineIndex = obj.optInt("sdpMLineIndex", 0);
            if (!candidate.isEmpty()) {
                peerConnection.addIceCandidate(new IceCandidate(sdpMid, sdpMLineIndex, candidate));
            }
        });

        Data.browserStreamStopped.observe(this, sender -> {
            if (sender != null && sender == activeSender) {
                closePeerConnection();
                statusTV.setText(R.string.stream_ended);
            }
        });
    }

    private void handleBrowserOffer(User sender, JSONObject offerJson) {
        closePeerConnection();
        activeSender = sender;
        statusTV.setText(getString(R.string.receiving_stream_from, sender.getName()));

        PeerConnection.RTCConfiguration rtcConfig = new PeerConnection.RTCConfiguration(Collections.emptyList());
        rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;

        peerConnection = factory.createPeerConnection(rtcConfig, new CustomPeerConnectionObserver() {
            @Override
            public void onIceCandidate(IceCandidate iceCandidate) {
                super.onIceCandidate(iceCandidate);
                if (activeSender == null) return;
                try {
                    JSONObject msg = new JSONObject();
                    msg.put("action", "webrtc-ice");
                    msg.put("candidate", iceCandidate.sdp);
                    msg.put("sdpMid", iceCandidate.sdpMid);
                    msg.put("sdpMLineIndex", iceCandidate.sdpMLineIndex);
                    activeSender.sendWebSocketMessage(WebRTCSignallingSession.path, msg.toString());
                } catch (JSONException e) {
                    Log.e(TAG, "ICE JSON error: " + e.getMessage());
                }
            }

            @Override
            public void onTrack(RtpTransceiver transceiver) {
                super.onTrack(transceiver);
                if (transceiver != null && transceiver.getReceiver() != null
                        && transceiver.getReceiver().track() instanceof VideoTrack videoTrack) {
                    runOnUiThread(() -> videoTrack.addSink(remoteRenderer));
                }
            }

            @Override
            public void onAddStream(MediaStream mediaStream) {
                super.onAddStream(mediaStream);
                if (mediaStream != null && !mediaStream.videoTracks.isEmpty()) {
                    VideoTrack videoTrack = mediaStream.videoTracks.get(0);
                    runOnUiThread(() -> videoTrack.addSink(remoteRenderer));
                }
            }
        });

        if (peerConnection == null) return;

        String sdp = offerJson.optString("sdp", "");
        SessionDescription remoteOffer = new SessionDescription(SessionDescription.Type.OFFER, sdp);
        peerConnection.setRemoteDescription(new CustomSDPObserver() {
            @Override
            public void onSetSuccess() {
                super.onSetSuccess();
                MediaConstraints constraints = new MediaConstraints();
                constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"));
                constraints.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
                peerConnection.createAnswer(new CustomSDPObserver() {
                    @Override
                    public void onCreateSuccess(SessionDescription answerSdp) {
                        super.onCreateSuccess(answerSdp);
                        peerConnection.setLocalDescription(new CustomSDPObserver(), answerSdp);
                        try {
                            JSONObject reply = new JSONObject();
                            reply.put("action", "webrtc-answer");
                            reply.put("sdp", answerSdp.description);
                            reply.put("sdptype", answerSdp.type.canonicalForm());
                            sender.sendWebSocketMessage(WebRTCSignallingSession.path, reply.toString());
                        } catch (JSONException e) {
                            Log.e(TAG, "Answer JSON error: " + e.getMessage());
                        }
                    }
                }, constraints);
            }
        }, remoteOffer);
    }

    private void closePeerConnection() {
        if (peerConnection != null) {
            try { peerConnection.close(); } catch (Exception ignored) {}
            peerConnection = null;
        }
    }

    @Override
    protected void onDestroy() {
        closePeerConnection();
        if (remoteRenderer != null) {
            remoteRenderer.release();
        }
        if (factory != null) {
            factory.dispose();
            factory = null;
        }
        if (eglBase != null) {
            eglBase.release();
            eglBase = null;
        }
        super.onDestroy();
    }
}
