import { LanguageCode } from '../types';
import { CompanionStateService } from './companionState';

export class AssistantBrain {
  /**
   * Generates a helpful, intelligent assistant reply for any voice or text prompt,
   * behaving like Google Assistant (Hey BlindSight).
   */
  static answer(prompt: string, langCode: LanguageCode = 'en'): string {
    const raw = prompt.trim();
    const low = raw.toLowerCase();
    const clean = low.replace(/[^a-z0-9\s]/g, ' ').replace(/\s+/g, ' ').trim();

    // 1. Math and Calculations
    const mathReply = this.tryMath(clean, langCode);
    if (mathReply) return mathReply;

    // 2. Memory Lookups ("where are my keys", "where did i put my wallet")
    const memoryReply = this.tryMemoryLookup(clean, langCode);
    if (memoryReply) return memoryReply;

    // 3. Time & Date
    if (this.matches(clean, ['what time is it', 'what is the time', 'tell me the time', 'time now', 'current time', 'time'])) {
      const timeStr = new Date().toLocaleTimeString([], { hour: 'numeric', minute: '2-digit' });
      return langCode === 'hi'
        ? `वर्तमान समय ${timeStr} है।`
        : `The current time is ${timeStr}.`;
    }

    if (this.matches(clean, ['what is today s date', 'what is the date', 'what date is today', 'today s date', 'what day is today', 'what day is it', 'date'])) {
      const dateStr = new Date().toLocaleDateString(undefined, { weekday: 'long', year: 'numeric', month: 'long', day: 'numeric' });
      return langCode === 'hi'
        ? `आज ${dateStr} है।`
        : `Today is ${dateStr}.`;
    }

    // 4. Battery Level Check
    // This used to answer with a fixed, confident percentage. Nothing in the web
    // app ever read a battery - the number was invented, and a user who planned a
    // journey around it would be planning around a lie. The Android app does read
    // the real phone battery; this one says what it cannot see.
    if (this.containsAny(clean, ['battery', 'battery status', 'battery level', 'how much battery', 'check battery', 'what is my battery'])) {
      return langCode === 'hi'
        ? 'मैं यहाँ से बैटरी नहीं पढ़ सकता। एंड्रॉयड ऐप अपने फ़ोन की असली बैटरी बताता है।'
        : 'I cannot read a battery from here. In the Android app I can tell you your phone battery; on the web I cannot see either your phone or your glasses.';
    }

    // 5. Flashlight / Torch
    if (this.containsAny(clean, ['turn on flashlight', 'turn on torch', 'flashlight on', 'torch on', 'light on'])) {
      this.toggleWebTorch(true);
      return langCode === 'hi' ? 'टॉर्च चालू कर दी गई है।' : 'Flashlight turned on.';
    }
    if (this.containsAny(clean, ['turn off flashlight', 'turn off torch', 'flashlight off', 'torch off', 'light off'])) {
      this.toggleWebTorch(false);
      return langCode === 'hi' ? 'टॉर्च बंद कर दी गई है।' : 'Flashlight turned off.';
    }

    // 6. Device Status / Reflex Status
    if (this.containsAny(clean, ['read status', 'system status', 'device status', 'sensors status', 'status report'])) {
      return langCode === 'hi'
        ? 'सिस्टम स्थिति: वॉयस सहायक तैयार है और आवाछ इसी डिवाइस पर बोली जाती है। दूरी संवेदक केवल चश्मा जुड़े होने पर ही मापते हैं - वे लगभग एक मीटर आगे तक देखते हैं। चश्मे के बिना मैं कुछ नहीं माप सकता।'
        : 'System status: voice assistant ready, and speech is spoken by this device. The distance sensors measure only while the glasses are connected - they read about a metre ahead, not further. Without the glasses I cannot measure anything.';
    }

    // 7. Name & Identity ("whats your name", "who are you", "aapka naam kya hai")
    if (this.containsAny(clean, [
      'what is your name', 'whats your name', 'what s your name', 'your name',
      'who are you', 'what are you', 'aapka naam kya hai', 'tumhara naam kya hai',
      'tera naam kya hai', 'naam kya hai', 'introduce yourself'
    ])) {
      return langCode === 'hi'
        ? 'मेरा नाम ब्लाइंडसाइट है! मैं आपका समर्पित विज़न गाइड और वॉयस साथी हूँ।'
        : "My name is BlindSight! I'm your dedicated visual guide, mobility protector, and voice companion.";
    }

    // 8. BlindSight Smart Glasses & Features
    if (this.containsAny(clean, ['what is blindsight', 'about blindsight'])) {
      return langCode === 'hi'
        ? 'ब्लाइंडसाइट आगस्तय वर्मा और लव्यांश वर्मा द्वारा बनाई गई सहायक स्मार्ट ग्लास प्रणाली है। तीन लेज़र दूरी संवेदक लगभग एक मीटर आगे की बाधाओं को मापते हैं, कैमरा दृश्य का वर्णन जोड़ता है, और सब कुछ दिखाने के बजाय बोलकर बताया जाता है।'
        : // Corrected against the real hardware: three VL53L0X laser time-of-flight
        // sensors (about 1.2 m indoors), not ultrasonic echolocation, and not
        // "2 meters" - a number nothing in the system ever measured.
        'BlindSight is an assistive smart glasses system designed by Aagastaya Verma and Lavyansh Verma. Three laser distance sensors measure obstacles about a metre ahead, a camera adds scene description, and everything is spoken rather than shown.';
    }

    if (this.containsAny(clean, ['how does echolocation work', 'how do ultrasonic sensors work', 'how does reflex work'])) {
      // The glasses measure with laser time-of-flight, not sound pulses, and
      // they have no haptic motor - the phone vibrates and speaks instead.
      return 'Each sensor fires an invisible infrared laser pulse and times how long the light takes to bounce back, which gives the distance in centimetres. Three narrow beams cover left, centre and right. Under 25 centimetres it says stop, under 45 it tells you which way to steer, and under about a metre it says proceed carefully. Your phone speaks the warning and vibrates.';
    }

    if (this.containsAny(clean, ['what can you do', 'features', 'how to use', 'help me', 'commands'])) {
      return 'I can do many things for you: 1. Report obstacles measured by your glasses. 2. Remember items for you—just say: remember my keys are on the shelf. 3. Describe camera scenes. 4. Calculate numbers, tell time, and answer questions. 5. Reply in English, Hindi, Punjabi or Bengali.';
    }

    // 8. Jokes & Entertainment
    if (this.containsAny(clean, ['tell me a joke', 'say a joke', 'make me laugh', 'funny'])) {
      const jokes = [
        "Why did the computer go to the eye doctor? Because it needed to improve its web-sight!",
        "Why don't scientists trust atoms? Because they make up everything!",
        "What do you call a pair of smart glasses that loves music? Audio spectacles!",
        "Why did the smartphone need glasses? Because it lost its contacts!",
        "What is an AI's favorite snack? Micro-chips!"
      ];
      return jokes[Math.floor(Math.random() * jokes.length)];
    }

    // 9. Navigation Advice & Safety
    if (this.containsAny(clean, ['can i walk', 'is it safe', 'guide me', 'navigation tips', 'how do i walk', 'is path clear'])) {
      // Honest range: the reflex bands act from about 1 m, not 2 m, and the
      // sensors cannot promise coverage the hardware does not have.
      return 'Keep your head level and proceed at your own pace. Your glasses warn you from about one metre, tell you which way to steer under 45 centimetres, and say stop under 25 centimetres. They work without any network.';
    }

    // 10. General Knowledge Quick Answers
    if (this.containsAny(clean, ['capital of india', 'capital of bharat'])) {
      return 'The capital of India is New Delhi.';
    }
    if (this.containsAny(clean, ['prime minister of india', 'pm of india'])) {
      return 'The Prime Minister of India is Narendra Modi.';
    }
    if (this.containsAny(clean, ['president of india'])) {
      return 'The President of India is Droupadi Murmu.';
    }
    if (this.containsAny(clean, ['capital of france'])) {
      return 'The capital of France is Paris.';
    }
    if (this.containsAny(clean, ['capital of usa', 'capital of america', 'capital of the united states'])) {
      return 'The capital of the United States is Washington, D.C.';
    }
    if (this.containsAny(clean, ['speed of light'])) {
      return 'The speed of light in a vacuum is approximately 299,792 kilometers per second, or about 186,282 miles per second.';
    }

    // 11. Greetings & Casual Chat
    if (this.matches(clean, ['hey', 'hi', 'hello', 'hey there', 'hello there', 'good morning', 'good evening', 'namaste'])) {
      return langCode === 'hi'
        ? 'नमस्ते! मैं ब्लाइंडसाइट हूँ। मैं सुन रही हूँ, बताइए क्या सहायता करूँ?'
        : "Hello! I'm BlindSight. I am listening and ready to assist you. What can I do for you today?";
    }

    if (this.containsAny(clean, ['how are you', 'how are you doing'])) {
      return "I'm running smoothly and all sensors are alert! How can I help you right now?";
    }

    if (this.containsAny(clean, ['thank you', 'thanks'])) {
      return "You're very welcome! I'm always right here with you.";
    }

    // 12. Scene description trigger without camera active
    if (this.containsAny(clean, ['describe', 'what is in front of me', 'what is around me', 'look for me', 'look ahead', 'what do you see'])) {
      return 'To describe the scene, tap the camera icon in the top header to capture a live frame with your camera, then ask me to describe it!';
    }

    // 13. Intelligent Conversational Fallback (warm, natural, never robotic)
    if (langCode === 'hi') {
      return `यह बहुत अच्छा प्रश्न है! मैं आपकी मदद और सुरक्षा के लिए तैयार हूँ। आप मुझसे समय, बैटरी, गणित या आगे का दृश्य देखने को कह सकते हैं।`;
    }

    return `That's a thoughtful question! I am right here walking with you. You can ask me to calculate, check your battery or time, tell a joke, or say 'describe the scene' whenever you need help seeing ahead.`;
  }

  // --- Helper: Math expressions ---
  private static tryMath(clean: string, langCode: LanguageCode): string | null {
    const plusMatch = clean.match(/(?:what is\s+)?(\d+(?:\.\d+)?)\s*(?:plus|\+)\s*(\d+(?:\.\d+)?)/);
    if (plusMatch) {
      const a = parseFloat(plusMatch[1]);
      const b = parseFloat(plusMatch[2]);
      const res = a + b;
      return langCode === 'hi' ? `${a} जमा ${b} बराबर ${res} है।` : `${a} plus ${b} is ${res}.`;
    }

    const minusMatch = clean.match(/(?:what is\s+)?(\d+(?:\.\d+)?)\s*(?:minus|\-)\s*(\d+(?:\.\d+)?)/);
    if (minusMatch) {
      const a = parseFloat(minusMatch[1]);
      const b = parseFloat(minusMatch[2]);
      const res = a - b;
      return langCode === 'hi' ? `${a} घटाव ${b} बराबर ${res} है।` : `${a} minus ${b} is ${res}.`;
    }

    const multMatch = clean.match(/(?:what is\s+)?(\d+(?:\.\d+)?)\s*(?:times|multiplied by|\*)\s*(\d+(?:\.\d+)?)/);
    if (multMatch) {
      const a = parseFloat(multMatch[1]);
      const b = parseFloat(multMatch[2]);
      const res = a * b;
      return langCode === 'hi' ? `${a} गुणा ${b} बराबर ${res} है।` : `${a} times ${b} is ${res}.`;
    }

    const divMatch = clean.match(/(?:what is\s+)?(\d+(?:\.\d+)?)\s*(?:divided by|\/)\s*(\d+(?:\.\d+)?)/);
    if (divMatch) {
      const a = parseFloat(divMatch[1]);
      const b = parseFloat(divMatch[2]);
      if (b === 0) return 'Division by zero is undefined.';
      const res = +(a / b).toFixed(2);
      return langCode === 'hi' ? `${a} भाग ${b} बराबर ${res} है।` : `${a} divided by ${b} is ${res}.`;
    }

    return null;
  }

  // --- Helper: Memory / item lookup ---
  private static tryMemoryLookup(clean: string, langCode: LanguageCode): string | null {
    const whereMatch = clean.match(/(?:where is my|where are my|where did i put my|where did i leave my|find my)\s+(.+)/);
    if (whereMatch) {
      const target = whereMatch[1].trim();
      const facts = CompanionStateService.getFacts();
      const matched = facts.find(f => f.toLowerCase().includes(target));
      if (matched) {
        return langCode === 'hi'
          ? `आपकी स्मृति के अनुसार: ${matched}।`
          : `According to your saved memory: ${matched}.`;
      } else {
        return langCode === 'hi'
          ? `मुझे आपकी याददाश्त में "${target}" की जानकारी नहीं मिली। आप कह सकते हैं: "याद रखो ${target} मेज पर है"।`
          : `I don't have a record of where your ${target} is yet. You can teach me anytime by saying: remember my ${target} is on the desk.`;
      }
    }
    return null;
  }

  // --- Web Torch / Flashlight Helper ---
  static async toggleWebTorch(enable: boolean): Promise<boolean> {
    try {
      if (typeof navigator === 'undefined' || !navigator.mediaDevices) return false;
      const stream = await navigator.mediaDevices.getUserMedia({ video: { facingMode: 'environment' } });
      const track = stream.getVideoTracks()[0];
      const capabilities = (track as any).getCapabilities?.() || {};
      if (capabilities.torch) {
        await (track as any).applyConstraints({ advanced: [{ torch: enable }] });
        return true;
      }
    } catch {}
    return false;
  }

  private static matches(clean: string, candidates: string[]): boolean {
    return candidates.includes(clean);
  }

  private static containsAny(clean: string, keywords: string[]): boolean {
    return keywords.some(k => clean.includes(k));
  }
}
