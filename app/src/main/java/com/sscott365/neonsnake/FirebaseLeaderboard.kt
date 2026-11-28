package com.sscott365.neonsnake

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query

class FirebaseLeaderboard {
    private val auth = FirebaseAuth.getInstance()
    private val db = FirebaseFirestore.getInstance()

    fun ensureSignedIn(onComplete: (Boolean) -> Unit) {
        val user = auth.currentUser
        if (user != null) {
            onComplete(true)
            return
        }

        auth.signInAnonymously()
            .addOnSuccessListener { onComplete(true) }
            .addOnFailureListener { onComplete(false) }
    }

    fun submitBestScore(score: Int, onComplete: (Boolean) -> Unit) {
        val user = auth.currentUser ?: run {
            onComplete(false)
            return
        }

        val docRef = db.collection("leaderboard").document(user.uid)

        docRef.get()
            .addOnSuccessListener { snapshot ->
                val currentBest = snapshot.getLong("bestScore") ?: 0L
                val bestScore = maxOf(score, currentBest.toInt())

                val data = hashMapOf(
                    "uid" to user.uid,
                    "bestScore" to bestScore,
                    "updatedAt" to FieldValue.serverTimestamp()
                )

                docRef.set(data)
                    .addOnSuccessListener { onComplete(true) }
                    .addOnFailureListener { onComplete(false) }
            }
            .addOnFailureListener { onComplete(false) }
    }

    fun loadTopScores(limit: Long = 10, onResult: (List<Pair<String, Int>>) -> Unit) {
        db.collection("leaderboard")
            .orderBy("bestScore", Query.Direction.DESCENDING)
            .limit(limit)
            .get()
            .addOnSuccessListener { snapshot ->
                val rows = snapshot.documents.mapNotNull { doc ->
                    val name = doc.getString("uid") ?: return@mapNotNull null
                    val score = doc.getLong("bestScore")?.toInt() ?: return@mapNotNull null
                    name to score
                }
                onResult(rows)
            }
            .addOnFailureListener {
                onResult(emptyList())
            }
    }
}