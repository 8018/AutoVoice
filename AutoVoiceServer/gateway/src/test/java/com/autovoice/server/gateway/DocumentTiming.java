package com.autovoice.server.gateway;

import java.util.Arrays;
import java.util.Random;

/** Time the real Java document completion path, excluding downstream network writes. */
public class DocumentTiming {
    public static void main(String[] args) {
        for (boolean markdown : new boolean[]{false,true}) {
            var samples = new long[120];
            var first = new long[samples.length];
            var total = new long[samples.length];
            var random = new Random(42);
            var phrases = new String[]{"明天北京的天气怎么样","开车到附近的火车站","打开车里的空调",
                    "导航去上海虹桥机场","今天适合去公园散步吗","播放一首轻音乐"};
            for (int n=-30; n<samples.length; n++) {
                var text = new StringBuilder();
                while (text.length()<24000) {
                    var phrase = phrases[random.nextInt(phrases.length)];
                    text.append(markdown ? "**"+phrase+"**。\n" : phrase);
                }
                text.setLength(24000);
                int[] chars = {0};
                var guard = new TravelDocumentInterceptor(() -> true,(kind,s) -> {
                    if ("error".equals(kind)) throw new AssertionError("unexpected rejection");
                    chars[0]+=s.length();
                });
                guard.accept("start","");
                long begin = System.nanoTime();
                for (int i=0;i<text.length();i+=320) {
                    guard.accept("delta",text.substring(i,Math.min(text.length(),i+320)));
                    if (i==0 && n>=0) first[n]=System.nanoTime()-begin;
                }
                if (chars[0]==0) throw new AssertionError("no early delivery");
                long start=System.nanoTime();
                guard.accept("complete","");
                if (n>=0) samples[n]=System.nanoTime()-start;
                if (n>=0) total[n]=System.nanoTime()-begin;
                if (chars[0]!=24000) throw new AssertionError("incomplete");
            }
            Arrays.sort(samples);
            Arrays.sort(first);
            Arrays.sort(total);
            System.out.println("markdown="+markdown+" firstBatchP95="+first[113]/1e6
                    +" finishP95="+samples[113]/1e6+" fullP95="+total[113]/1e6);
        }
    }
}
