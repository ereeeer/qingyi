package app.qingyi
import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.*

// Debug-only rich English target page for emulator auto-test:
// big title, body, light-gray small text, bold, rows with right arrow, search box, dark block.
class TestPageActivity : Activity() {
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(56, 100, 56, 80) }
    fun add(v: TextView) = box.addView(v)
    add(TextView(this).apply { text = "The Morning Gazette"; textSize = 34f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 24, 0, 8) })
    add(TextView(this).apply { text = "Updated five minutes ago by the city desk"; textSize = 13f; setTextColor(Color.rgb(150,150,150)); setPadding(0, 0, 0, 24) })
    box.addView(EditText(this).apply { hint = "Search the news"; setSingleLine() })
    add(TextView(this).apply { text = "Breaking: the river bridge reopens after a long winter of repairs"; textSize = 24f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 36, 0, 12) })
    add(TextView(this).apply { text = "Workers finished the final inspection before sunrise, and buses crossed the bridge again for the first time since November."; textSize = 19f; setPadding(0, 0, 0, 24); setLineSpacing(0f, 1.25f) })
    // rows with right-side arrow
    listOf("Weather forecast for the weekend", "Train times and platform changes", "Library opening hours", "Market prices this morning", "School holiday calendar").forEach { row ->
      val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 28, 0, 28) }
      line.addView(TextView(this).apply { text = row; textSize = 20f; layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
      line.addView(TextView(this).apply { text = "›"; textSize = 26f; gravity = Gravity.END })
      box.addView(line)
    }
    add(TextView(this).apply {
      text = "Editors pick: a quiet garden hidden behind the old station"
      textSize = 21f; setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(38, 70, 83)); setPadding(32, 40, 32, 40)
    })
    val paras = listOf(
      "The quick brown fox jumps over the lazy dog near the river bank.",
      "Learning a new language takes patience, practice, and a little courage every day.",
      "The city library opens early in the morning and closes late at night.",
      "She packed her bag, checked the weather, and walked to the station before sunrise.",
      "Good software should be fast, stable, and easy for ordinary people to use.",
      "The mountain road winds through pine forests and small villages beside the lake.",
      "Please remember to save your work before you close the application window.",
      "Scientists discovered a new species of frog in the rainforest last year.",
      "The train to the capital leaves every hour from platform number three.",
      "Fresh bread, hot soup, and a cup of tea make a simple winter dinner.",
      "He studied mathematics at university and now teaches children in his hometown.",
      "The museum will display ancient maps, paintings, and photographs this spring.",
      "Walking along the beach at sunset, we watched the waves roll onto the sand.",
      "A healthy diet includes vegetables, fruit, whole grains, and enough clean water.",
      "The committee agreed to repair the bridge before the rainy season begins.",
      "Her voice was calm and clear as she explained the plan to the whole team.",
      "Travelers should keep their passports safe and arrive at the airport early.",
      "The old lighthouse has guided ships safely into the harbor for a hundred years.",
      "Reading books before bed helps many people relax and sleep more deeply.",
      "The garden is full of roses, sunflowers, and herbs that smell wonderful in summer.",
      "Engineers tested the new bridge design with computer models and real measurements.",
      "If you practice speaking English every day, your confidence will grow quickly.",
      "The market sells fresh fish, local cheese, honey, and vegetables from nearby farms.",
      "Children laughed and played in the park while their parents talked under the trees.",
      "This translation test checks whether words stay in place while the page scrolls.",
      "A careful reader notices small changes in tone, rhythm, and meaning across a long article that keeps unfolding paragraph after paragraph without any pause at all.",
      "The committee published its full report on Tuesday, including maps, budgets, and a timetable that stretches from early spring to the end of next year."
    )
    paras.forEachIndexed { i, p ->
      add(TextView(this).apply { text = "Story ${i+1}: $p"; textSize = 21f; setPadding(0, 36, 0, 36); setLineSpacing(0f, 1.25f) })
      if (i % 6 == 5) add(TextView(this).apply { text = "Section note ${i/6+1}: small gray caption under the story above"; textSize = 13f; setTextColor(Color.rgb(160,160,160)); setPadding(0, 0, 0, 24) })
    }
    setContentView(ScrollView(this).apply { addView(box) })
  }
}
