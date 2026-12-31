package com.naseem.whatsappai

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.util.Base64
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import com.google.firebase.database.ChildEventListener
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.ValueEventListener
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private val ROOM = "room1"
    private lateinit var db: DatabaseReference
    private lateinit var statusText: TextView

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null

    private var isCaller = false
    private var callActive = false

    private val pickImageLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { sendPhoto(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        val callButton: Button = findViewById(R.id.callButton)
        val endCallButton: Button = findViewById(R.id.endCallButton)
        val sendPhotoButton: Button = findViewById(R.id.sendPhotoButton)

        db = FirebaseDatabase.getInstance().reference.child("calls").child(ROOM)

        requestPermissionsIfNeeded()
        initWebRTC()
        listenForIncomingCall()
        listenForIncomingPhoto()

        callButton.setOnClickListener { startCall() }
        endCallButton.setOnClickListener { endCall() }
        sendPhotoButton.setOnClickListener { pickImageLauncher.launch("image/*") }
    }

    private fun requestPermissionsIfNeeded() {
        val needed = arrayOf(Manifest.permission.RECORD_AUDIO)
        val missing = needed.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
        }
    }

    private fun initWebRTC() {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions()
        )
        peerConnectionFactory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    private fun createPeerConnection(): PeerConnection? {
        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers)

        return peerConnectionFactory?.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                candidate ?: return
                val candidateMap = mapOf(
                    "sdpMid" to candidate.sdpMid,
                    "sdpMLineIndex" to candidate.sdpMLineIndex,
                    "candidate" to candidate.sdp
                )
                val node = if (isCaller) "callerCandidates" else "calleeCandidates"
                db.child(node).push().setValue(candidateMap)
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                runOnUiThread { statusText.text = "Call: $state" }
            }

            override fun onAddStream(stream: MediaStream?) {}
            override fun onDataChannel(p0: DataChannel?) {}
            override fun onIceConnectionReceivingChange(p0: Boolean) {}
            override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
            override fun onAddTrack(p0: RtpReceiver?, p1: Array<out MediaStream>?) {}
            override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
            override fun onRemoveStream(p0: MediaStream?) {}
            override fun onRenegotiationNeeded() {}
        })
    }

    private fun addLocalAudio() {
        val audioSource = peerConnectionFactory?.createAudioSource(MediaConstraints())
        val audioTrack = peerConnectionFactory?.createAudioTrack("AUDIO_TRACK", audioSource)
        val stream = peerConnectionFactory?.createLocalMediaStream("STREAM")
        if (audioTrack != null) stream?.addTrack(audioTrack)
        stream?.let { peerConnection?.addStream(it) }
    }

    private fun startCall() {
        if (callActive) return
        isCaller = true
        callActive = true
        peerConnection = createPeerConnection()
        addLocalAudio()

        peerConnection?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                desc ?: return
                peerConnection?.setLocalDescription(emptySdpObserver(), desc)
                val offerMap = mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                db.child("offer").setValue(offerMap)
                runOnUiThread { statusText.text = "Calling..." }
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())

        db.child("answer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (!isCaller || !callActive) return
                val type = snapshot.child("type").getValue(String::class.java)
                val sdp = snapshot.child("sdp").getValue(String::class.java)
                if (type != null && sdp != null) {
                    val desc = SessionDescription(SessionDescription.Type.fromCanonicalForm(type), sdp)
                    peerConnection?.setRemoteDescription(emptySdpObserver(), desc)
                }
            }
            override fun onCancelled(error: DatabaseError) {}
        })

        db.child("calleeCandidates").addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                addRemoteCandidate(snapshot)
            }
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun listenForIncomingCall() {
        db.child("offer").addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (callActive) return
                val type = snapshot.child("type").getValue(String::class.java)
                val sdp = snapshot.child("sdp").getValue(String::class.java)
                if (type != null && sdp != null) {
                    answerCall(sdp)
                }
            }
            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun answerCall(remoteSdp: String) {
        isCaller = false
        callActive = true
        peerConnection = createPeerConnection()
        addLocalAudio()

        val offerDesc = SessionDescription(SessionDescription.Type.OFFER, remoteSdp)
        peerConnection?.setRemoteDescription(emptySdpObserver(), offerDesc)

        peerConnection?.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {
                desc ?: return
                peerConnection?.setLocalDescription(emptySdpObserver(), desc)
                val answerMap = mapOf("type" to desc.type.canonicalForm(), "sdp" to desc.description)
                db.child("answer").setValue(answerMap)
                runOnUiThread { statusText.text = "In call" }
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(p0: String?) {}
            override fun onSetFailure(p0: String?) {}
        }, MediaConstraints())

        db.child("callerCandidates").addChildEventListener(object : ChildEventListener {
            override fun onChildAdded(snapshot: DataSnapshot, previousChildName: String?) {
                addRemoteCandidate(snapshot)
            }
            override fun onChildChanged(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onChildRemoved(snapshot: DataSnapshot) {}
            override fun onChildMoved(snapshot: DataSnapshot, previousChildName: String?) {}
            override fun onCancelled(error: DatabaseError) {}
        })
    }

    private fun addRemoteCandidate(snapshot: DataSnapshot) {
        val sdpMid = snapshot.child("sdpMid").getValue(String::class.java)
        val sdpMLineIndex = snapshot.child("sdpMLineIndex").getValue(Long::class.java)?.toInt()
        val candidate = snapshot.child("candidate").getValue(String::class.java)
        if (sdpMid != null && sdpMLineIndex != null && candidate != null) {
            peerConnection?.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
        }
    }

    private fun emptySdpObserver(): SdpObserver = object : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) {}
        override fun onSetFailure(p0: String?) {}
    }

    private fun endCall() {
        peerConnection?.close()
        peerConnection = null
        callActive = false
        db.removeValue()
        statusText.text = "Call ended"
    }

    private fun sendPhoto(uri: Uri) {
        val input = contentResolver.openInputStream(uri)
        val original = BitmapFactory.decodeStream(input)
        val targetWidth = 800
        val targetHeight = (targetWidth.toDouble() / original.width * original.height).toInt()
        val scaled = Bitmap.createScaledBitmap(original, targetWidth, targetHeight, true)
        val stream = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 70, stream)
        val base64 = Base64.encodeToString(stream.toByteArray(), Base64.DEFAULT)

        val photoData = mapOf(
            "data" to base64,
            "timestamp" to System.currentTimeMillis()
        )
        FirebaseDatabase.getInstance().reference.child("photos").child(ROOM).setValue(photoData)
        Toast.makeText(this, "Photo sent", Toast.LENGTH_SHORT).show()
    }

    private fun listenForIncomingPhoto() {
        FirebaseDatabase.getInstance().reference.child("photos").child(ROOM)
            .addValueEventListener(object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    val base64 = snapshot.child("data").getValue(String::class.java) ?: return
                    val bytes = Base64.decode(base64, Base64.DEFAULT)
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    saveImageToGallery(bitmap)
                }
                override fun onCancelled(error: DatabaseError) {}
            })
    }

    private fun saveImageToGallery(bitmap: Bitmap) {
        val fileName = "WhatsAppAI_${UUID.randomUUID()}.jpg"
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "WhatsAppAI")
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), null, null)
        runOnUiThread {
            Toast.makeText(this, "Photo received", Toast.LENGTH_SHORT).show()
        }
    }
}
