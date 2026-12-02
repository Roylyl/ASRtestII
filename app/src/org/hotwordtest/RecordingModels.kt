package org.hotwordtest

import android.content.Context
import java.io.File

internal object RecordingModels {
 @Synchronized fun ensureModels(context: Context):File {
  val directory=File(context.filesDir,"model-1920")
  RecognizerModelCache.prepare(directory,File(context.applicationInfo.sourceDir))
  return directory
 }
 fun hotwordString(context: Context, terms:List<Pair<String,Float>>):String {
  val tokens=context.assets.open("models/1920/tokens.txt").bufferedReader().use{it.readLines()}.mapNotNull{it.substringBeforeLast(' ',"").takeIf{x->x.isNotEmpty()}}.toHashSet()
  return terms.map{ (word,score) ->
   require(word.length<=48 && !word.contains(':') && !word.contains('/') && !word.contains('#')) {"词语格式无效：$word"}
   val pieces=mutableListOf<String>();val latin=StringBuilder()
   fun flushLatin(){if(latin.isNotEmpty()){pieces.add(latin.toString());latin.clear()}}
   for(c in word){
    when {
     c in 'A'..'Z'||c in 'a'..'z' -> latin.append(c)
     c in '0'..'9' -> {require(c.toString() in tokens || "▁$c" in tokens){"模型词表不支持数字“$c”，请改用可识别的词语：$word"};latin.append(c)}
     c=='-'||c=='\'' -> {require(c.toString() in tokens || "▁$c" in tokens){"模型词表不支持符号“$c”：$word"};latin.append(c)}
     c.isWhitespace() -> flushLatin()
     c in '\u4e00'..'\u9fff' -> {flushLatin();require("▁$c" in tokens){"词语“$word”包含词表不支持的字“$c”"};pieces.add(c.toString())}
     else -> throw IllegalArgumentException("词语“$word”包含不支持的字符“$c”")
    }
   }
   flushLatin();require(pieces.isNotEmpty()){ "热词不能为空" };pieces.joinToString(" ")+" :"+score.toString()
  }.joinToString("/")
 }
 fun speakerDecisionJson(config:SpeakerDecisionConfig):org.json.JSONObject=org.json.JSONObject()
  .put("strong_match",config.strongMatch).put("weak_match",config.weakMatch)
  .put("new_speaker_max_similarity",config.newSpeakerMax).put("ambiguity_margin",config.ambiguityMargin).put("anonymous_cluster_threshold",config.clusterThreshold)
  .put("status","experimental_uncalibrated")
}
