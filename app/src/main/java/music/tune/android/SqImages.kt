package music.tune.android

import kotlin.math.abs

/**
 * Streaming stereo steering. Counterpart of sq/images.rs. This estimates
 * coherent, panned partials, not isolated sources. Work buffers belong to the
 * renderer. The dry path does not enter the FFT when both adjustments are off.
 */
internal class SqImages(rate: Int) {
    private companion object {
        const val N = 512
        const val H = N/2
        val hann = FloatArray(N) { PcmFft.hannWindow[it*2] }
    }
    private val left = FloatArray(N)
    private val right = FloatArray(N)
    private val delta = FloatArray(N)
    private val re = FloatArray(N)
    private val im = FloatArray(N)
    private val al = FloatArray(H)
    private val br = FloatArray(H)
    private val ab = FloatArray(H)
    private var index = 0
    private var age = 0
    private var wet = 0f
    private val ramp = 1f/maxOf(rate*.025f, 1f)

    private fun clear() {
        left.fill(0f)
        right.fill(0f)
        delta.fill(0f)
        al.fill(0f)
        br.fill(0f)
        ab.fill(0f)
        index = 0
        age = 0
        wet = 0f
    }

    private fun avg(old: Float, input: Float): Float {
        val v = old*.65f + input*.35f
        return if (abs(v)<1e-20f) 0f else v
    }
    private fun weight(p: Float) = minOf((p-.08f)/.34f, (.85f-p)/.43f).coerceIn(0f,1f)

    private fun analyze(lc: Int, rc: Int) {
        // Pack both channels into one transform. Bit-reverse both passes.
        for (i in 0 until N) {
            val j = PcmFft.bitRev[i] ushr 1
            val frame = (index+i) and (N-1)
            re[j] = hann[i]*left[frame]
            im[j] = hann[i]*right[frame]
        }
        PcmFft.transform(re,im,N)
        re[0]=0f
        im[0]=0f
        re[H]=0f
        im[H]=0f
        for (k in 1 until H) {
            val j=N-k
            val lr=(re[k]+re[j])*.5f
            val li=(im[k]-im[j])*.5f
            val rr=(im[k]+im[j])*.5f
            val ri=(re[j]-re[k])*.5f
            val a=lr*lr+li*li
            val b=rr*rr+ri*ri
            val cross=lr*rr+li*ri
            val l=avg(al[k],a)
            val r=avg(br[k],b)
            val c=avg(ab[k],cross)
            al[k]=l
            br[k]=r
            ab[k]=c
            var gain=0f
            if (c>0f && cross>0f && a+b>1e-10f && (a-b)*(l-r)>0f) {
                // Reject near-centre, hard-panned and decorrelated material.
                val pos=abs(l-r)/(l+r+2f*c)
                val now=abs(a-b)/(a+b+2f*cross)
                val coherence=((c*c/maxOf(l*r,1e-20f)-.8f)*5f).coerceIn(0f,1f)
                val mask=minOf(weight(pos),weight(now))*coherence
                val amount=if(l>r) lc else rc
                // Keep the old 1% steps bit-identical. Beyond them interpolate
                // to equal L/R (inward) or zero on the weaker channel (outward).
                // Use both pan estimates so a changing source stays on its side.
                val strength = abs(amount)
                val transfer = if (strength <= SqImageScale.LEGACY) .00075f * amount else {
                    val inward = (amount > 0) == (l > r)
                    val distance = if (inward) minOf(pos, now) else 1f - maxOf(pos, now)
                    val start = .00075f * SqImageScale.LEGACY
                    val fraction = (strength - SqImageScale.LEGACY).toFloat() /
                        (SqImageScale.CENTER - SqImageScale.LEGACY)
                    val magnitude = start + fraction * maxOf(0f, .5f * distance - start)
                    if (amount > 0) magnitude else -magnitude
                }
                gain=transfer*mask*mask*(3f-2f*mask)
            }
            re[k]=(lr+rr)*gain
            re[j]=re[k]
            im[k]=-(li+ri)*gain
            im[j]=-im[k]
        }
        for (i in 0 until N) {
            val j=PcmFft.bitRev[i] ushr 1
            if (j>i) {
                val r=re[j]
                val q=im[j]
                re[j]=re[i]
                im[j]=im[i]
                re[i]=r
                im[i]=q
            }
        }
        PcmFft.transform(re,im,N)
        for (i in 0 until N) {
            val other=hann[i xor H]
            val norm=hann[i]/((hann[i]*hann[i]+other*other)*N)
            delta[(index+i) and (N-1)]+=re[i]*norm
        }
    }

    fun process(frame: FloatArray, lc: Int, rc: Int) {
        val off=lc==0 && rc==0
        if (off && wet==0f) {
            if (age!=0) clear()
            return
        }
        val i=index
        val l=left[i]
        val r=right[i]
        val transfer=delta[i]
        left[i]=frame[0]
        right[i]=frame[1]
        delta[i]=0f
        index=(i+1) and (N-1)
        if (index%H==0) analyze(lc,rc)
        if (age<N) {
            age++
            return
        }
        wet=if (off) maxOf(0f,wet-ramp) else minOf(1f,wet+ramp)
        // The same transfer is subtracted and added, preserving the mono sum.
        val d=transfer.coerceIn(minOf(0f,maxOf(l-1f,-1f-r)),maxOf(0f,minOf(l+1f,1f-r)))
        frame[0]=frame[0]*(1f-wet)+(l-d)*wet
        frame[1]=frame[1]*(1f-wet)+(r+d)*wet
    }
}
