/* CrowdWatch screen language: English or Arabic (right to left).
   The pages are written in English; in Arabic mode every text on the screen is looked up in the
   dictionary below as it appears (the pages redraw every few seconds, so new text is translated
   as it is added). Names that come from the venue file (areas, units, the venue) and identifiers
   such as I1003 stay as they are, and so does everything people typed. The sentences the server
   writes are in i18n-server.js. Switching back to English restores the text. */
(function () {
  'use strict';
  // exact texts and phrases; a phrase with a space is also replaced inside a longer text
  var AR = {
    // header, sign in, navigation
    'CrowdWatch console': 'وحدة تحكم CrowdWatch', 'Control room console': 'وحدة غرفة التحكم', 'Officer name': 'اسم الضابط',
    'Control key': 'مفتاح التحكم', 'Sign in and check in': 'تسجيل الدخول وتأكيد الحضور', 'Sign in': 'تسجيل الدخول', 'Sign out': 'تسجيل الخروج',
    'User name': 'اسم المستخدم', 'Password': 'كلمة المرور', 'Use the control key instead': 'استخدام مفتاح التحكم بدلاً من ذلك',
    'Use my user name and password': 'استخدام اسم المستخدم وكلمة المرور',
    'Sign out and forget the key': 'تسجيل الخروج ونسيان المفتاح', 'The key is kept in this browser only. Scouts use': 'يُحفظ المفتاح في هذا المتصفح فقط. يستخدم الكشافة',
    'the plain dashboard is at': 'واللوحة البسيطة على', 'leave empty if the server has no key': 'اتركه فارغاً إذا لم يكن للخادم مفتاح',
    'e.g. Khalid': 'مثال: خالد', 'Search': 'بحث', 'Search areas, incidents (I1003), units': 'ابحث عن المناطق أو البلاغات (I1003) أو الوحدات',
    'Light': 'فاتح', 'Dark': 'داكن', 'Alerts': 'التنبيهات', 'LIVE': 'مباشر', 'OFFLINE': 'غير متصل',
    'Overview': 'نظرة عامة', 'Areas and crowd': 'المناطق والحشود', 'Incidents': 'البلاغات', 'Units and scouts': 'الوحدات والكشافة',
    'Lost persons': 'المفقودون', 'SOS and evacuation': 'الاستغاثة والإخلاء', 'Venue settings': 'إعدادات الموقع', 'System': 'النظام',
    'Server online': 'الخادم متصل', 'Server not answering': 'الخادم لا يستجيب', 'Automatic dispatch ON': 'الإرسال التلقائي مفعّل',
    'Automatic dispatch OFF': 'الإرسال التلقائي متوقف', 'Automatic dispatch': 'الإرسال التلقائي', 'archived incidents': 'بلاغات مؤرشفة',
    'devices online': 'أجهزة متصلة', 'Check in now': 'تأكيد الحضور الآن', 'Check in as': 'تأكيد الحضور باسم', 'On watch': 'في المناوبة',
    'Officer': 'الضابط', 'English': 'English', 'العربية': 'العربية',
    // levels, priorities, statuses
    'LOW': 'منخفض', 'MODERATE': 'متوسط', 'HIGH': 'مرتفع', 'CRITICAL': 'حرج', 'NORMAL': 'عادي',
    'Low': 'منخفض', 'Moderate': 'متوسط', 'High': 'مرتفع', 'Critical': 'حرج', 'Normal': 'عادي',
    'WAITING': 'بالانتظار', 'ASSIGNED': 'مُسند', 'ON_SCENE': 'في الموقع', 'ON SCENE': 'في الموقع', 'RESOLVED': 'محلول',
    'AVAILABLE': 'متاح', 'BUSY': 'مشغول', 'OFF_DUTY': 'خارج الخدمة', 'OFF DUTY': 'خارج الخدمة', 'UNREACHABLE': 'لا يمكن الوصول',
    'Available': 'متاح', 'Busy': 'مشغول', 'Off duty': 'خارج الخدمة', 'Unreachable': 'لا يمكن الوصول',
    'Open': 'مفتوح', 'Resolved': 'محلول', 'On scene': 'في الموقع', 'Waiting for a unit': 'بانتظار وحدة', 'waiting for a unit': 'بانتظار وحدة',
    'IN PROGRESS': 'جارٍ', 'MISSING': 'مفقود', 'Automatic': 'تلقائي', 'AUTO - review': 'تلقائي - للمراجعة',
    // overview
    'People on site': 'الأشخاص في الموقع', 'Areas HIGH or CRITICAL': 'مناطق مرتفعة أو حرجة', 'Open incidents': 'البلاغات المفتوحة',
    'Units available': 'الوحدات المتاحة', 'Awaiting review': 'بانتظار المراجعة', 'automatic dispatches': 'إرسالات تلقائية',
    'all areas below HIGH': 'كل المناطق دون المرتفع', 'Live floor plan': 'المخطط المباشر', 'Live alerts': 'التنبيهات المباشرة',
    'View all': 'عرض الكل', 'No alerts yet.': 'لا توجد تنبيهات بعد.', 'Map': 'الخريطة', 'Lanes': 'المسارات',
    'Venue map with live crowd levels': 'خريطة الموقع بمستويات الحشود المباشرة', 'Occupancy - last': 'الإشغال - آخر',
    'over the last hour': 'خلال الساعة الأخيرة', 'All areas by load': 'كل المناطق حسب الحمل',
    'The venue drawing: colour is the crowd level, blue dots are units, dashed green outlines are exits': 'مخطط الموقع: اللون مستوى الحشد، والنقاط الزرقاء وحدات، والحدود الخضراء المتقطعة مخارج',
    'Each row is a sector in walking order - colour is the crowd level, a pulsing outline means act now': 'كل صف قطاع بترتيب المشي - اللون مستوى الحشد، والحد النابض يعني تصرّف الآن',
    'Click an area to enter a head count': 'انقر على منطقة لإدخال عدد الأشخاص',
    // areas
    'Area': 'المنطقة', 'Sector': 'القطاع', 'Sectors': 'القطاعات', 'People': 'الأشخاص', 'Load': 'الحمل', 'Level': 'المستوى', 'Trend': 'الاتجاه',
    'Trend:': 'الاتجاه:', 'Units': 'الوحدات', 'Save count': 'حفظ العدد', 'Leads to': 'يؤدي إلى', 'staff only': 'للموظفين فقط',
    'Crowd flow': 'تدفق الحشد', 'hold flow': 'إيقاف التدفق', 'people a minute': 'شخص في الدقيقة', 'Count check': 'مطابقة العد',
    'Reset after a recount': 'إعادة الضبط بعد إعادة العد', 'People counted now': 'الأشخاص المعدودون الآن', 'do not add up': 'لا تتطابق',
    'no sensor data: the count may be out of date': 'لا توجد بيانات من الحساسات: قد يكون العدد قديماً',
    'flow held by units next to it': 'التدفق موقوف بوحدات مجاورة', 'sensor count doubtful:': 'عدد الحساس مشكوك فيه:',
    // incidents
    'Report incident': 'الإبلاغ عن حادثة', 'Report': 'إبلاغ', 'What': 'ماذا', 'Where': 'أين', 'Details': 'التفاصيل', 'Details:': 'التفاصيل:',
    'Contact': 'التواصل', 'Language': 'اللغة', 'optional': 'اختياري', 'Cancel': 'إلغاء', 'Close': 'إغلاق', 'Priority': 'الأولوية',
    'Status': 'الحالة', 'Status:': 'الحالة:', 'Unit': 'الوحدة', 'Reported': 'وقت البلاغ', 'Reporter': 'المُبلّغ', 'Reporter contact': 'تواصل المُبلّغ',
    'All open': 'كل المفتوحة', 'Review': 'مراجعة', 'Most urgent first. Click one for details, route and actions.': 'الأكثر إلحاحاً أولاً. انقر على بلاغ للتفاصيل والمسار والإجراءات.',
    'It is sent to the nearest free unit with the right skills': 'يُرسل إلى أقرب وحدة متاحة بالمهارات المناسبة',
    'What you see, who is involved': 'ما تراه ومن المعنيون', 'Approve dispatch': 'اعتماد الإرسال', 'Change unit': 'تغيير الوحدة',
    'Where is the danger?': 'أين الخطر؟', 'Only do this if you know that there is no danger.': 'لا تفعل ذلك إلا إذا كنت تعلم أنه لا خطر.',
    'Every unit is told to resume normal duties. Only do this if you know that the danger is over.': 'تُبلَّغ كل الوحدات بالعودة إلى مهامها المعتادة. لا تفعل ذلك إلا إذا كنت تعلم أن الخطر قد زال.',
    'The evacuation of the other zones goes on. Only do this if you know that the danger is over.': 'يستمر إخلاء المناطق الأخرى. لا تفعل ذلك إلا إذا كنت تعلم أن الخطر قد زال.',
    'not known yet: the ways out may lead through it': 'غير معروف بعد: قد تمر طرق الخروج عبره', 'NOT KNOWN': 'غير معروف',
    'Nobody has said where the danger is: the ways out may lead through it.': 'لم يذكر أحد مكان الخطر: قد تمر طرق الخروج عبره.',
    'Confirm on scene': 'تأكيد الوصول', 'Escalate': 'تصعيد', 'Reassign': 'إعادة إسناد', 'Send another unit': 'إرسال وحدة أخرى',
    'Resolve incident': 'إغلاق البلاغ', 'Resolve with a note': 'إغلاق مع ملاحظة', 'What was done': 'ما الذي تم', 'Timeline': 'التسلسل الزمني',
    'Route': 'المسار', 'Route:': 'المسار:', 'Walk': 'المشي', 'min walk': 'دقيقة مشي', 'no unit available': 'لا توجد وحدة متاحة',
    'reviewed by': 'روجع بواسطة', 'awaiting an officer': 'بانتظار ضابط', 'sent, not yet acknowledged': 'أُرسل ولم يُؤكَّد بعد',
    'acknowledged': 'تم التأكيد', 'on scene': 'في الموقع', 'not acknowledged - reminder sent': 'لم يُؤكَّد - أُرسل تذكير',
    // units
    'Unit and device': 'الوحدة والجهاز', 'Skills:': 'المهارات:', 'No task - ready to be sent': 'لا مهمة - جاهز للإرسال', 'CALLED FOR HELP': 'طلبت النجدة', 'Called for help': 'طلبت النجدة',
    'Called for help: gets no other task until this is closed': 'طلبت النجدة: لا تُسند إليها مهمة أخرى حتى يُغلق ذلك',
    '- never connected': '- لم يتصل أبداً', '- last contact': '- آخر اتصال', 'Device': 'الجهاز', 'Scout devices': 'أجهزة الكشافة',
    'Scouts open': 'يفتح الكشافة', 'tasks not yet acknowledged': 'مهام لم تُؤكَّد بعد',
    // lost persons
    'Lost person': 'شخص مفقود', 'Report a lost person': 'الإبلاغ عن شخص مفقود', 'Last seen at': 'آخر مكان شوهد فيه', 'Description': 'الوصف',
    'Age, clothes, hair, language, who they were with': 'العمر والملابس والشعر واللغة ومن كان معه', 'Send lookout': 'إرسال نشرة بحث',
    'No open lost-person cases.': 'لا توجد حالات مفقودين مفتوحة.', 'Found someone?': 'وجدت شخصاً؟', 'Person found...': 'شخص تم العثور عليه...',
    'Record found person': 'تسجيل شخص تم العثور عليه', 'Age, clothes, what they say': 'العمر والملابس وما يقوله',
    'Mark found': 'تحديد كموجود', 'Found at': 'عُثر عليه في', 'Open case': 'فتح الحالة', 'Meeting point': 'نقطة التجمع', 'the meeting point': 'نقطة التجمع',
    'This venue has no lost-person category.': 'لا يوجد في هذا الموقع تصنيف للمفقودين.', 'last seen': 'آخر مشاهدة',
    'For a person found alone. They are recorded as found, a unit looks after them, and open cases are listed to compare.': 'لشخص وُجد وحده. يُسجَّل كموجود وتعتني به وحدة وتُعرض الحالات المفتوحة للمقارنة.',
    // emergency
    'NOT EVERYTHING IS SHOWN.': 'لا يظهر كل شيء.', 'The server does not say:': 'لا يجيب الخادم عن:', 'Everything else is live. Trying again.': 'كل ما عدا ذلك مباشر. تجري المحاولة من جديد.',
    'An SOS would not be shown here: listen to the radio.': 'لن تظهر أي استغاثة هنا: استمع إلى اللاسلكي.', 'The server is not answering. Trying again.': 'الخادم لا يستجيب. تجري المحاولة من جديد.',
    'PARTLY LIVE': 'مباشر جزئياً', 'CONNECTING': 'جارٍ الاتصال', 'Server answers only in part': 'الخادم يجيب جزئياً فقط', 'Officer on watch: not known': 'الضابط المناوب: غير معروف',
    'evacuations, dangers and the officer': 'الإخلاءات والأخطار والضابط', 'alerts': 'التنبيهات', 'lost persons': 'المفقودون', 'public messages': 'الرسائل العامة',
    'venue settings': 'إعدادات الموقع', 'areas': 'المناطق', 'summary': 'الملخص', 'not known': 'غير معروف', 'Devices: not known': 'الأجهزة: غير معروفة', 'Automatic dispatch not known': 'الإرسال التلقائي: غير معروف',
    'Not known: the server has not said it yet.': 'غير معروف: لم يخبر الخادم به بعد.',
    'Who needs help': 'من يحتاج المساعدة', 'Somebody else, or not known': 'شخص آخر، أو غير معروف', 'Needs help': 'يحتاج المساعدة',
    'Did one of your units call for help itself?': 'هل طلبت إحدى وحداتك النجدة لنفسها؟', 'Did it call for help itself?': 'هل طلبت النجدة لنفسها؟', 'NOBODY IS ON THE WAY': 'لا أحد في الطريق', 'at': 'في', 'It needs help itself': 'هي نفسها تحتاج المساعدة',
    'SOS': 'استغاثة', 'Send SOS': 'إرسال استغاثة', 'SOS - someone needs help now': 'استغاثة - شخص يحتاج مساعدة الآن',
    'A CRITICAL incident: the nearest free units are sent at once': 'بلاغ حرج: تُرسل أقرب الوحدات المتاحة فوراً',
    'What is happening': 'ماذا يحدث', 'SOS from the control room': 'استغاثة من غرفة التحكم', 'Evacuation': 'الإخلاء', 'Evacuation plan': 'خطة الإخلاء',
    'Zone': 'النطاق', 'Choose an area or sector': 'اختر منطقة أو قطاعاً', 'Preview plan': 'معاينة الخطة', 'Start evacuation': 'بدء الإخلاء',
    'Go on anyway': 'المتابعة رغم ذلك', 'Go on without the other server?': 'المتابعة من دون الخادم الآخر؟',
    'This server can reach neither the witness nor the standby. It may be cut off from the network': 'لا يصل هذا الخادم إلى الشاهد ولا إلى الخادم الاحتياطي. قد يكون معزولاً عن الشبكة',
    'Only do this if you know that the other server is not in charge, for example because it is switched off. If both take changes there are two versions of the venue. This is logged with your name.': 'لا تفعل ذلك إلا إذا كنت تعلم أن الخادم الآخر ليس مسؤولاً، مثلاً لأنه مطفأ. إن قبل الخادمان التغييرات فستكون هناك نسختان من الموقع. يُسجَّل ذلك باسمك.',
    'This server takes changes again. Make sure that the other server is not in charge as well': 'يقبل هذا الخادم التغييرات من جديد. تأكد من أن الخادم الآخر ليس مسؤولاً أيضاً',
    'Extend the evacuation': 'توسيع الإخلاء', 'Another zone': 'نطاق آخر', 'End this zone only': 'إنهاء هذا النطاق فقط',
    'is in progress. Units in the zone guide people to their exit; others keep exits clear.': 'جارٍ. توجّه الوحدات داخل النطاق الناس إلى مخرجهم، وتُبقي الأخرى المخارج خالية.',
    'Preview first: every public area is sent to its nearest exit outside the zone, by a route that avoids the zone.': 'عاين أولاً: تُوجَّه كل منطقة عامة إلى أقرب مخرج لها خارج النطاق بمسار يتجنبه.',
    'End evacuation': 'إنهاء الإخلاء', 'Open plan': 'فتح الخطة', 'Dismiss': 'تجاهل', 'From': 'من', 'Exit': 'المخرج', 'Exits': 'المخارج',
    'All out': 'خروج الجميع', 'in zone': 'داخل النطاق', 'Every unit is told at once and public routes avoid the zone': 'تُبلَّغ كل الوحدات فوراً وتتجنب المسارات العامة النطاق',
    'Estimated time until everyone in the zone is out:': 'الوقت المقدّر حتى يخرج الجميع من النطاق:', 'Broadcast to every unit': 'بث إلى كل الوحدات',
    'Send broadcast': 'إرسال البث', 'Message': 'الرسالة', 'Sent to every device and the radio gateway': 'يُرسل إلى كل جهاز وإلى بوابة اللاسلكي',
    'Alarm': 'إنذار', 'Alarm input': 'إدخال إنذار', 'Raise alarm': 'إطلاق الإنذار', 'Fire zones': 'مناطق الحريق', 'Areas': 'المناطق',
    'For a fire or other alarm panel without a connection (panels can POST /api/alarm). A unit is sent to check at once and an evacuation of the sector is proposed.': 'للوحة إنذار حريق أو غيرها بلا اتصال (يمكن للوحات الإرسال إلى ‎/api/alarm). تُرسل وحدة للتحقق فوراً ويُقترح إخلاء القطاع.',
    'Public messages': 'الرسائل العامة', 'Public screens and PA': 'الشاشات العامة والإذاعة', 'Approve and send': 'اعتماد وإرسال', 'Reject': 'رفض',
    'No drafts waiting.': 'لا توجد مسودات بالانتظار.', 'Your own message': 'رسالتك', 'Send to screens and PA': 'إرسال إلى الشاشات والإذاعة',
    'e.g. Gate C is closed, please use Gate B': 'مثال: البوابة C مغلقة، يرجى استخدام البوابة B', 'Recent:': 'الأخيرة:',
    'The system drafts messages (busy areas, evacuation, long-missing persons). Nothing reaches the public until an officer approves it.': 'يكتب النظام مسودات الرسائل (المناطق المزدحمة، الإخلاء، المفقودون لفترة طويلة). لا يصل شيء إلى الجمهور قبل اعتماد ضابط.',
    'DANGER WHERE YOU ARE': 'خطر في المكان الذي أنت فيه', 'DANGER: tap to read': 'خطر: اضغط للقراءة',
    'I am out': 'خرجتُ', 'You are out of the dangerous place?': 'هل خرجت من المكان الخطر؟', 'Where are you now?': 'أين أنت الآن؟',
    'You were told to stop. Are you INSIDE?': 'طُلب منك التوقف. هل أنت في الداخل؟', 'I am inside': 'أنا في الداخل',
    'Told to get out, and still there as far as we know:': 'طُلب منها الخروج، وما زالت هناك حسب علمنا:',
    'EVACUATION IN PROGRESS:': 'الإخلاء جارٍ:',
    'The server cannot be reached. Trying again...': 'تعذّر الوصول إلى الخادم. تُعاد المحاولة...', 'No answer yet: trying again...': 'لا رد بعد: تُعاد المحاولة...',
    'NOT CONFIRMED: the server does not answer. Look whether it was done before you repeat it.': 'لم يُؤكد: الخادم لا يستجيب. تحقق مما إذا تم الأمر قبل أن تكرره.', 'The server does not answer.': 'الخادم لا يستجيب.',
    'Open the standby server': 'افتح الخادم الاحتياطي', 'Sound on': 'الصوت يعمل', 'Sound off': 'الصوت مغلق', 'Click for sound': 'انقر لتشغيل الصوت',
    // alerts
    'All': 'الكل', 'No alerts of this kind.': 'لا توجد تنبيهات من هذا النوع.', 'Newest': 'الأحدث', 'Older alerts are in the reports and the database': 'التنبيهات الأقدم في التقارير وقاعدة البيانات',
    // settings
    'Supervision': 'الإشراف', 'Check-in every': 'تأكيد الحضور كل', 'Crowd levels': 'مستويات الحشد', 'Acknowledge within': 'التأكيد خلال',
    'Archive after': 'الأرشفة بعد', 'Radio gateway': 'بوابة اللاسلكي', 'not configured': 'غير مُعدّة', 'configured': 'مُعدّة',
    'These settings come from the venue file. Edit it and restart to change them.': 'تأتي هذه الإعدادات من ملف الموقع. عدّله وأعد التشغيل لتغييرها.',
    'Incident categories': 'تصنيفات البلاغات', 'Code': 'الرمز', 'Label': 'الوصف', 'This browser': 'هذا المتصفح', 'Switch light or dark': 'تبديل الفاتح والداكن',
    'Plain dashboard': 'اللوحة البسيطة', 'Automatic rules': 'القواعد التلقائية', 'Sensor checks': 'فحص الحساسات', 'Follow-through': 'المتابعة',
    'Reinforcement': 'التعزيز', 'Scheduled peaks': 'الذروات المجدولة', 'Shift changes': 'تبديل المناوبات', 'Handover report': 'تقرير التسليم',
    'Handover report now': 'تقرير التسليم الآن', 'Current situation for the officer coming on watch': 'الوضع الحالي للضابط المستلم', 'Download': 'تنزيل',
    'They act while automatic dispatch is ON (sensor checks, shifts and handover reports always run).': 'تعمل أثناء تفعيل الإرسال التلقائي (فحص الحساسات والمناوبات وتقارير التسليم تعمل دائماً).',
    'none yet': 'لا شيء بعد', 'now': 'الآن', 'Start': 'ابدأ', 'Enter': 'إدخال', 'Acknowledge': 'تأكيد الاستلام', 'Messages': 'الرسائل', 'Reason': 'السبب',
    'Bring to': 'أحضره إلى', 'Mark': 'تحديد',
    // accounts and audit
    'wrong user name or password, or the account is switched off': 'اسم المستخدم أو كلمة المرور غير صحيحة، أو الحساب موقوف',
    'wrong code from the authenticator app': 'رمز تطبيق المصادقة غير صحيح',
    'this code was used already: wait for the next one in your app': 'استُخدم هذا الرمز من قبل: انتظر الرمز التالي في تطبيقك',
    'the company directory cannot be asked at the moment: try again shortly, or sign in with an account that has its own CrowdWatch password': 'لا يمكن سؤال دليل الشركة الآن: أعد المحاولة بعد قليل، أو سجّل الدخول بحساب له كلمة مرور خاصة في CrowdWatch',
    'too many people are signing in at the moment: try again in a few seconds': 'عدد كبير يسجّل الدخول الآن: أعد المحاولة بعد ثوانٍ',
    'password must have at least 8 characters': 'يجب أن تتكون كلمة المرور من 8 أحرف على الأقل',
    'this password is one of the first that anyone would guess: choose another': 'هذه من أول كلمات المرور التي يخمّنها أي شخص: اختر غيرها',
    'the current password is wrong': 'كلمة المرور الحالية غير صحيحة', 'wrong reset code': 'رمز إعادة التعيين غير صحيح',
    'no valid reset code for this user: ask an administrator': 'لا يوجد رمز إعادة تعيين صالح لهذا المستخدم: اسأل مسؤولاً',
    'the reset code has expired: ask an administrator for a new one': 'انتهت صلاحية رمز إعادة التعيين: اطلب رمزاً جديداً من مسؤول',
    'Password changed.': 'تم تغيير كلمة المرور.', 'New password set: sign in with it.': 'تم تعيين كلمة مرور جديدة: سجّل الدخول بها.',
    'Users and access': 'المستخدمون والصلاحيات', 'Two-step sign-in': 'الدخول بخطوتين', 'Set up two-step sign-in': 'إعداد الدخول بخطوتين',
    'Switch on': 'تفعيل', 'Switch off': 'إيقاف', 'Current code': 'الرمز الحالي', 'Code from the app': 'الرمز من التطبيق', 'Two-step': 'خطوتان',
    'Code from your authenticator app': 'الرمز من تطبيق المصادقة', 'Open in the authenticator app': 'فتح في تطبيق المصادقة', 'no two-step': 'بلا خطوتين',
    'Switch two-step off (lost phone)': 'إيقاف الخطوتين (هاتف مفقود)', 'enter the 6-digit code from your authenticator app': 'أدخل الرمز المكوّن من 6 أرقام من تطبيق المصادقة',
    'On: signing in also needs the code from your authenticator app.': 'مفعّل: يتطلب الدخول أيضاً رمز تطبيق المصادقة.',
    'Off. With it on, signing in needs a 6-digit code from an app on your phone as well as the password, so a stolen password is not enough. Recommended for administrators.': 'متوقف. عند تفعيله يتطلب الدخول رمزاً من 6 أرقام من تطبيق على هاتفك إضافة إلى كلمة المرور، فلا تكفي كلمة مرور مسروقة. يُنصح به للمسؤولين.', 'Users': 'المستخدمون', 'Role': 'الدور', 'Can sign in': 'يمكنه الدخول', 'Save user': 'حفظ المستخدم',
    'Audit log': 'سجل التدقيق', 'Show audit log': 'عرض سجل التدقيق', 'Check audit log': 'فحص سجل التدقيق', 'Time': 'الوقت', 'User': 'المستخدم', 'Action': 'الإجراء', 'Result': 'النتيجة',
    'Scout device codes': 'رموز أجهزة الكشافة', 'Issue new code': 'إصدار رمز جديد', 'Cancel code': 'إلغاء الرمز', 'Signed in as': 'مسجّل باسم',
    'OPERATOR': 'مشغّل', 'OFFICER': 'ضابط', 'ADMIN': 'مسؤول', 'DESKTOP': 'سطح المكتب', 'DEVICE': 'جهاز', 'SCOUT': 'كشاف',
    'OK': 'تم', 'REFUSED': 'مرفوض', 'empty keeps the current password': 'اتركها فارغة للإبقاء على كلمة المرور الحالية',
    'Each scout phone gets its own code that only works for its unit. A new code cancels the old one.': 'يحصل كل هاتف كشاف على رمز خاص يعمل لوحدته فقط. الرمز الجديد يلغي القديم.',
    'Every change made here or on the network is recorded with the name of the person who made it.': 'يُسجَّل كل تغيير هنا أو عبر الشبكة باسم من قام به.',
    // scout page
    'CrowdWatch Scout': 'كشاف CrowdWatch', 'Enter your unit ID (and the scout key you were given) to start.': 'أدخل رقم وحدتك (ورمز الجهاز أو مفتاح الكشافة) للبدء.',
    'Unit ID, e.g. A03': 'رقم الوحدة، مثال A03', 'Device code or scout key': 'رمز الجهاز أو مفتاح الكشافة', 'Scout key': 'مفتاح الكشافة',
    'No task. Stand by.': 'لا مهمة. ابقَ على أهبة الاستعداد.', 'Person FOUND (I am with them)': 'تم العثور على الشخص (أنا معه)',
    'Found - I am with them': 'تم العثور عليه - أنا معه', 'I found someone who is lost': 'وجدت شخصاً تائهاً', 'PLEASE ACKNOWLEDGE': 'يرجى تأكيد الاستلام',
    'Do not send it': 'لا ترسله', 'Not sent yet. Send it now?': 'لم يُرسل بعد. هل ترسله الآن؟', 'Person found': 'عُثر على الشخص', 'No task.': 'لا مهمة.',
    'Key not accepted: tap Change unit and enter the scout key.': 'المفتاح غير مقبول: اضغط تغيير الوحدة وأدخل الرمز.',
    'Closing note (optional)': 'ملاحظة الإغلاق (اختياري)', 'Send SOS from your position?': 'إرسال استغاثة من موقعك؟', 'What is happening? (optional)': 'ماذا يحدث؟ (اختياري)',
    'Describe the person you found (age, clothes, language)': 'صف الشخص الذي وجدته (العمر، الملابس، اللغة)', 'Their contact or companion (optional)': 'وسيلة تواصله أو مرافقه (اختياري)',
    'Stay with the person.': 'ابقَ مع الشخص.',
    'SOUND IS OFF: tap here to hear new orders': 'الصوت متوقف: اضغط هنا لتسمع الأوامر الجديدة', 'EVACUATION: tap to read': 'إخلاء: اضغط للقراءة', 'NEW TASK: tap to read': 'مهمة جديدة: اضغط للقراءة', 'NEW MESSAGE: tap to read': 'رسالة جديدة: اضغط للقراءة',
    'YOU': 'أنت', 'Seen': 'قرأتها', 'Choose where you are.': 'اختر مكانك.', 'SEND SOS': 'أرسل الاستغاثة', 'SENDING SOS...': 'جارٍ إرسال الاستغاثة...', 'SOS SENT': 'أُرسلت الاستغاثة', 'SOS NOT SENT YET': 'لم تُرسل الاستغاثة بعد', 'SOS REFUSED: USE THE RADIO': 'رُفضت الاستغاثة: استخدم اللاسلكي',
    'You are off duty and get no tasks.': 'أنت خارج الخدمة ولا تصلك مهام.', 'You did not answer, so you get no tasks.': 'لم تُجب، لذلك لا تصلك مهام.', 'I am here again': 'عدتُ، أنا هنا',
    'Keep the screen of this phone on: asleep, it hears no orders.': 'أبقِ شاشة هذا الهاتف مضاءة: عندما ينام لا يسمع الأوامر.',
    'This link is for another unit or key. Go on with it?': 'هذا الرابط لوحدة أخرى أو لمفتاح آخر. هل تتابع به؟', 'Photo': 'صورة',
    'Reports': 'التقارير', 'Replay': 'إعادة العرض', 'Sites': 'المواقع', 'Venue editor': 'محرر الموقع', 'Messages': 'الرسائل', 'Send': 'إرسال',
    'Download for Excel (CSV)': 'تنزيل لبرنامج Excel (CSV)', 'Print / save as PDF': 'طباعة / حفظ PDF', 'Show': 'عرض', 'Play': 'تشغيل', 'Pause': 'إيقاف مؤقت',
    'Weather and heat stress': 'الطقس والإجهاد الحراري', 'Record': 'تسجيل', 'Visitor help page': 'صفحة مساعدة الزوار', 'Print help QR codes': 'طباعة رموز QR للمساعدة',
    'Open the help page': 'فتح صفحة المساعدة', 'Your password': 'كلمة مرورك', 'Change password': 'تغيير كلمة المرور', 'Current password': 'كلمة المرور الحالية',
    'Personal data requests': 'طلبات البيانات الشخصية', 'Export as a file': 'تصدير كملف', 'Erase the selected': 'مسح المحدد',
    'Erase this text everywhere': 'مسح هذا النص من كل مكان', 'Name, phone or e-mail': 'الاسم أو الهاتف أو البريد الإلكتروني', 'Text': 'النص',
    'Nothing found in incidents.': 'لم يُعثر على شيء في البلاغات.',
    'Erase this text everywhere it stands?': 'هل تريد مسح هذا النص من كل مكان يظهر فيه؟', 'This cannot be undone.': 'لا يمكن التراجع عن ذلك.', 'Erase': 'مسح',
    'Under data-protection law (PDPL, GDPR) a person may ask for a copy of their data or for it to be deleted. Search by name, phone or e-mail; export what is found, or erase it - the rest of each record stays for statistics. That someone searched or erased is in the audit log, what they searched for is not.': 'بموجب قانون حماية البيانات (PDPL وGDPR) يحق للشخص طلب نسخة من بياناته أو حذفها. ابحث بالاسم أو الهاتف أو البريد الإلكتروني، ثم صدّر ما يُعثر عليه أو امسحه، ويبقى باقي كل سجل للإحصاءات. يُسجَّل في سجل التدقيق أن شخصاً بحث أو مسح، لا ما بحث عنه.',
    'Erasing an incident also clears its messages, photos and every text that repeats it. Erasing the text itself clears it wherever it stands, also where it belongs to another incident.': 'مسح بلاغ يمسح أيضاً رسائله وصوره وكل نص يكرره. ومسح النص نفسه يزيله من كل مكان يظهر فيه، حتى لو كان يخص بلاغاً آخر.', 'Forgot password?': 'نسيت كلمة المرور؟',
    'Make a reset code': 'إنشاء رمز إعادة تعيين', 'Busiest areas': 'أكثر المناطق ازدحاماً', 'Incidents per day': 'البلاغات يومياً', 'By category': 'حسب التصنيف',
    'Response': 'الاستجابة', 'People on site by hour': 'الأشخاص في الموقع حسب الساعة', 'Alerts until then': 'التنبيهات حتى ذلك الوقت', 'Add an area': 'إضافة منطقة',
    'Download venue file': 'تنزيل ملف الموقع', 'Save on the server': 'حفظ على الخادم', 'No messages yet.': 'لا توجد رسائل بعد.', 'I am here': 'أنا هنا',
    'Start duty': 'بدء المناوبة', 'End duty': 'إنهاء المناوبة', 'Send to the control room': 'إرسال إلى غرفة التحكم', 'Message to the control room': 'رسالة إلى غرفة التحكم',
    'Where am I': 'أين أنا', 'End your duty now?': 'إنهاء مناوبتك الآن؟', 'Write a message or add a photo.': 'اكتب رسالة أو أضف صورة.',
    'What do you need?': 'ماذا تحتاج؟', 'I lost someone': 'فقدت شخصاً', 'Someone is unwell': 'شخص مريض', 'I found a lost person': 'وجدت شخصاً تائهاً', 'Other help': 'مساعدة أخرى',
    'Where are you?': 'أين أنت؟', 'Describe it': 'صف ما حدث', 'Your phone number (so staff can call you)': 'رقم هاتفك (ليتصل بك الموظفون)', 'Send for help': 'اطلب المساعدة',
    'Who, what they wear, what happened': 'من، ماذا يرتدي، ماذا حدث',
    'Thank you. Staff have been told and are on their way. Please stay where you are.': 'شكراً. تم إبلاغ الموظفين وهم في الطريق إليك. يرجى البقاء في مكانك.',
    'Thank you. The control room has been told. Please stay where you are.': 'شكراً. تم إبلاغ غرفة التحكم. يرجى البقاء في مكانك.',
    'Too many reports at the moment: please ask a member of staff or call the emergency number.': 'بلاغات كثيرة في هذه اللحظة: يرجى سؤال أحد الموظفين أو الاتصال برقم الطوارئ.',
    // places nobody is led through, silent phones, a console nobody uses, an unencrypted connection
    'Choose the place': 'اختر المكان', 'Choose what it is': 'اختر نوع الحادثة', 'Choose a unit': 'اختر وحدة', 'Choose where you are': 'اختر مكانك', 'Choose where you are.': 'اختر مكانك.',
    'Tap what you need first.': 'اضغط أولاً على ما تحتاجه.', 'Nobody is led through:': 'لا يُوجَّه أحد عبر:', 'Lead nobody through:': 'لا توجّه أحداً عبر:', 'NOT SAFE': 'غير آمن', 'BLOCKED': 'مسدود', 'NO WAY OUT': 'لا مخرج', 'NO UNIT THERE': 'لا وحدة هناك',
    'Blocked and dangerous places': 'أماكن مسدودة وخطرة', 'Only the passage to': 'الممر المؤدي إلى فقط', 'the whole place': 'المكان كله', 'What is wrong': 'ما المشكلة',
    'Evacuation plans, public routes and the ways of your units lead around these places. The place of an alarm is one of them at once, until an officer dismisses the alarm or ends the evacuation.': 'خطط الإخلاء والمسارات العامة وطرق وحداتك تلتف حول هذه الأماكن. ومكان أي إنذار يصبح واحداً منها فوراً، إلى أن يتجاهل ضابط الإنذار أو يُنهي الإخلاء.',
    'e.g. door jammed, lift broken': 'مثال: باب عالق، مصعد معطل', 'It is dangerous there (smoke, collapse): nobody is sent there unless a person decides it': 'المكان خطر (دخان، انهيار): لا يُرسل أحد إليه إلا بقرار من شخص',
    'For a fire raise the alarm instead: it also sends a unit to check and proposes the evacuation.': 'عند الحريق أطلق الإنذار بدلاً من ذلك: فهو يرسل أيضاً وحدة للتحقق ويقترح الإخلاء.', 'Mark this place': 'سجّل هذا المكان', 'Open it again': 'افتحه مجدداً',
    'People and units are led through it again at once. Only do this if you know that it is safe.': 'يُوجَّه الناس والوحدات عبره مجدداً فوراً. لا تفعل ذلك إلا إذا كنت متأكداً أنه آمن.',
    'No phone connected - call by radio': 'لا هاتف متصلاً - اتصل باللاسلكي', 'Not encrypted: use HTTPS': 'الاتصال غير مشفّر: استخدم HTTPS',
    'This connection is not encrypted: others in the same network can read your password. Use the https:// address if there is one.': 'هذا الاتصال غير مشفّر: يمكن لغيرك في الشبكة نفسها قراءة كلمة مرورك. استخدم عنوان https:// إن وُجد.',
    'Nobody has used this console for a while. Sign in to go on. An SOS is still shown and sounded here.': 'لم يستخدم أحد هذه الوحدة منذ مدة. سجّل الدخول للمتابعة. ما زالت الاستغاثات تظهر وتُسمع هنا.',
    'The server is not answering: an SOS would not be shown here.': 'الخادم لا يستجيب: لن تظهر أي استغاثة هنا.', 'This console was signed out. It does not show or sound an SOS any more.': 'سُجّل الخروج من هذه الوحدة. لم تعد الاستغاثات تظهر أو تُسمع هنا.',
    'EVACUATION PROPOSED': 'إخلاء مقترح',
    // a unit that was told to stop before a fire
    'GO ON:': 'تابع:', 'The STOP is over: you may go in now.': 'انتهى أمر التوقف: يمكنك الدخول الآن.',
    'GO IN:': 'ادخل:', 'The control room has decided that you go in.': 'قررت غرفة التحكم أن تدخل.',
    'STOP before': 'توقف قبل', 'Do not go in. Tell the control room what you see: it decides whether you go in.': 'لا تدخل. أخبر غرفة التحكم بما تراه: هي تقرر هل تدخل.',
    'Somebody may be in danger there. Ask the unit what it sees, and the emergency services; then decide.': 'قد يكون هناك شخص في خطر. اسأل الوحدة عما تراه، واسأل خدمات الطوارئ؛ ثم قرر.',
    'It goes in as soon as it reads this, although nobody is sent there otherwise.': 'ستدخل فور قراءة هذا، مع أنه لا يُرسل أحد إلى هناك عادةً.', 'Send it in': 'أرسلها إلى الداخل', 'Call it back': 'استدعها للعودة',
    'Press again: send in': 'اضغط مجدداً: الإرسال إلى الداخل',
    'Report it as an incident': 'تسجيله كبلاغ', 'VISITOR': 'زائر',
    'In an emergency call the venue\'s staff or the emergency number. Your details are only used to help you and are deleted after 30 days.': 'في حالة الطوارئ اتصل بموظفي الموقع أو برقم الطوارئ. تُستخدم بياناتك لمساعدتك فقط وتُحذف بعد 30 يوماً.',
    'Need help? / تحتاج مساعدة؟': 'تحتاج مساعدة؟', 'Phone battery': 'بطارية الهاتف', 'DRILL': 'تمرين',
    '- training server: nothing here is real, nothing is saved, the real venue is not affected.': '- خادم للتدريب: لا شيء هنا حقيقي، ولا يُحفظ شيء، ولا يتأثر الموقع الحقيقي.',
 'automatic incident(s) await your review.': 'بلاغات تلقائية بانتظار مراجعتك.',
    'An officer must check in now.': 'يجب أن يؤكد ضابط حضوره الآن.', 'automatic incident(s) await review.': 'بلاغات تلقائية بانتظار المراجعة.', 'you are there': 'أنت هناك', 'ask the control room': 'اسأل غرفة التحكم', '(acknowledged)': '(تم التأكيد)',
    // units, lost persons, emergency
    'on their issued phone with the scout key. Tasks arrive there and on the radio gateway; a task that is not acknowledged within the set minutes is sent again and then raised as an alert.': 'على الهاتف المسلَّم لهم برمز الجهاز أو مفتاح الكشافة. تصل المهام إليه وإلى بوابة اللاسلكي؛ والمهمة التي لا تُؤكَّد خلال الدقائق المحددة تُرسل مجدداً ثم يُرفع بها تنبيه.',
    'On the case': 'المسؤول عن الحالة', 'phone or where they wait': 'الهاتف أو مكان الانتظار', 'where reported': 'مكان البلاغ',
    'The lookout stops for every unit and the person is brought to': 'يتوقف البحث لدى كل الوحدات ويُحضَر الشخص إلى', 'Nothing here.': 'لا شيء هنا.',
    'No open incidents.': 'لا توجد بلاغات مفتوحة.', 'e.g. Bring the child to ARRIVALS-1': 'مثال: أحضر الطفل إلى ARRIVALS-1',
    'e.g. person collapsed near gate A4': 'مثال: شخص انهار قرب البوابة A4', 'Evacuation of': 'إخلاء',
    'Choose a zone and press Preview to see where everyone would be sent.': 'اختر نطاقاً واضغط معاينة لترى إلى أين يُوجَّه الجميع.',
    'No plan: the venue has no exits defined or the zone is unknown.': 'لا خطة: لم تُحدد مخارج للموقع أو النطاق غير معروف.',
    '- from walking times, exit flows and corridor capacities in the venue file; people present now': '- من أوقات المشي وتدفق المخارج وسعة الممرات في ملف الموقع، وعدد الموجودين الآن',
    'Texts and photos between the unit and the control room': 'النصوص والصور بين الوحدة وغرفة التحكم', 'loading photo...': 'جارٍ تحميل الصورة...',
    'Open the camera view': 'فتح عرض الكاميرا', 'Write here': 'اكتب هنا', 'REJECTED': 'مرفوضة', 'APPROVED': 'معتمدة',
    // reports, replay, sites
    'Busiest times, incidents, how quickly units acknowledged and arrived, missed check-ins': 'أكثر الأوقات ازدحاماً، والبلاغات، وسرعة تأكيد الوحدات ووصولها، وتأكيدات الحضور الفائتة',
    'Choose the period and press Show.': 'اختر الفترة واضغط عرض.', 'Print / save as PDF': 'طباعة / حفظ PDF', 'median minutes to acknowledge': 'وسيط دقائق التأكيد',
    '90% acknowledged within (min)': '90% أُكّدت خلال (دقيقة)', 'median minutes to on scene': 'وسيط دقائق الوصول', '90% on scene within (min)': '90% وصلت خلال (دقيقة)',
    'check-in overdue': 'تأخر تأكيد الحضور', 'unit did not answer': 'وحدة لم تُجب', 'incidents': 'بلاغات', 'automatic': 'تلقائية', 'Peak': 'الذروة', 'When': 'متى',
    'Busiest hour': 'أكثر ساعة ازدحاماً', 'No counts recorded in this period.': 'لا توجد أعداد مسجلة في هذه الفترة.', 'Median to on scene': 'وسيط الوصول', 'Category': 'التصنيف',
    'To': 'إلى', 'units': 'وحدات', 'open': 'مفتوح', 'Switch light or dark theme': 'تبديل المظهر الفاتح والداكن', 'current': 'حالي', 'archived': 'مؤرشف',
    // what an alert is about, where it is not an area, a unit or an incident
    'weather': 'الطقس', 'officer': 'الضابط', 'rules': 'القواعد', 'all': 'الكل', 'count': 'العدّ', 'automation': 'الإرسال التلقائي', 'handover': 'التسليم',
    'alert': 'تنبيه', 'message': 'رسالة', 'photo': 'صورة', 'venue': 'الموقع',
    'How the crowd moved, minute by minute, with the alerts of the time - for reviews after an event (up to 24 hours at a time)': 'حركة الحشد دقيقة بدقيقة مع تنبيهات ذلك الوقت، للمراجعة بعد أي حدث (24 ساعة على الأكثر في كل مرة)',
    'No counts were recorded in this period.': 'لم تُسجَّل أعداد في هذه الفترة.', 'Minute': 'الدقيقة',
    'Loading the sites...': 'جارٍ تحميل المواقع...', 'areas HIGH or CRITICAL': 'مناطق مرتفعة أو حرجة', 'open incidents': 'بلاغات مفتوحة', 'people': 'أشخاص',
    'Open this site': 'فتح هذا الموقع', 'NOT ANSWERING': 'لا يستجيب', 'not answering': 'لا يستجيب',
    // venue editor
    'This venue has no drawing (map: line), so there is nothing to place areas on. Add a map: line to the venue file first.': 'لا يوجد مخطط لهذا الموقع (سطر map:)، فلا مكان لوضع المناطق. أضف سطر map: إلى ملف الموقع أولاً.',
    'Drag an area to move it, drag its blue corner to resize it; click it to type exact numbers. Moved areas turn violet.': 'اسحب المنطقة لنقلها، واسحب زاويتها الزرقاء لتغيير حجمها، أو انقر عليها لكتابة الأرقام بدقة. تتحول المناطق المنقولة إلى البنفسجي.',
    'No area selected': 'لم تُحدد منطقة', 'Click an area on the drawing.': 'انقر على منطقة في المخطط.', 'Floor area m\u00B2 (optional)': 'مساحة الأرضية م\u00B2 (اختياري)',
    'It appears in the middle of the drawing; drag it into place. Link it to its neighbours in the venue file (link: lines).': 'تظهر في وسط المخطط، فاسحبها إلى مكانها. اربطها بجاراتها في ملف الموقع (أسطر link:).',
    'Capacity': 'السعة', 'Name': 'الاسم', 'Type': 'النوع', 'Add': 'إضافة', 'Save': 'حفظ', 'Apply': 'تطبيق', 'width': 'العرض', 'height': 'الارتفاع',
    // settings, users
    'This venue has no automatic dispatch rule. Switching it is logged with your name.': 'لا توجد قاعدة إرسال تلقائي لهذا الموقع. يُسجَّل التبديل باسمك.',
    'No reading in the last 3 hours. A weather station can send it as a count line (weather,38,40) or enter it here.': 'لا قراءة خلال آخر 3 ساعات. يمكن لمحطة طقس إرسالها كسطر عدّ (weather,38,40)، أو أدخلها هنا.',
    'Temperature \u00B0C': 'الحرارة \u00B0م', 'Humidity %': 'الرطوبة %',
    'Visitors scan a QR code in an area and report a lost person, someone unwell or a person they found - in English or Arabic, without an app. Print one code per area.': 'يمسح الزوار رمز QR في المنطقة ويبلغون عن شخص مفقود أو مريض أو شخص وجدوه، بالعربية أو الإنجليزية ومن دون تطبيق. اطبع رمزاً لكل منطقة.',
    'New password (at least 8 characters)': 'كلمة المرور الجديدة (8 أحرف على الأقل)',
    'On, and required for your role: signing in also needs the code from your authenticator app. If the phone is lost, an administrator can reset it.': 'مفعّل ومطلوب لدورك: يتطلب الدخول أيضاً رمز تطبيق المصادقة. إن فُقد الهاتف يستطيع مسؤول إعادة ضبطه.',
    'Off. With it on, signing in needs a 6-digit code from an app on your phone as well as the password, so a stolen password is not enough. Required for officers and administrators.': 'متوقف. عند تفعيله يتطلب الدخول رمزاً من 6 أرقام من تطبيق على هاتفك إضافة إلى كلمة المرور، فلا تكفي كلمة مرور مسروقة. مطلوب للضباط والمسؤولين.',
    'Add CrowdWatch to an authenticator app (Google Authenticator, Microsoft Authenticator, Aegis ...) with this key, or open the link on the phone, then enter the code the app shows.': 'أضف CrowdWatch إلى تطبيق مصادقة (Google Authenticator أو Microsoft Authenticator أو Aegis ...) بهذا المفتاح، أو افتح الرابط على الهاتف، ثم أدخل الرمز الذي يعرضه التطبيق.',
    'Your role needs a code from an authenticator app as well as the password': 'يحتاج دورك إلى رمز من تطبيق مصادقة إضافة إلى كلمة المرور', 'two-step not set up': 'لم تُعدّ الخطوتان',
    'Signs in with the company directory (LDAP / Active Directory)': 'يدخل بدليل الشركة (LDAP / Active Directory)', 'Forgot password: user name': 'نسيان كلمة المرور: اسم المستخدم',
    'Reset code': 'رمز إعادة التعيين', 'Set the new password': 'تعيين كلمة المرور الجديدة', 'Ask an administrator for a reset code first': 'اطلب رمز إعادة تعيين من مسؤول أولاً',
    'Reset the count check?': 'إعادة ضبط مطابقة العد؟', 'Reset': 'إعادة ضبط',
    'Only do this after a full recount: the total now becomes the new starting point.': 'افعل ذلك فقط بعد إعادة عدّ كاملة: يصبح المجموع الحالي نقطة البداية الجديدة.',
    'Select the incidents to erase first.': 'حدد أولاً البلاغات المطلوب مسحها.', 'The server cannot be reached.': 'لا يمكن الوصول إلى الخادم.', 'The control key is missing or wrong.': 'مفتاح التحكم ناقص أو غير صحيح.',
    'Your session has ended (it ends after a while without activity) - please sign in again.': 'انتهت جلستك (تنتهي بعد فترة بلا نشاط) - يرجى تسجيل الدخول مجدداً.',
    'The server says: too many requests.': 'يقول الخادم: طلبات كثيرة جداً.', 'Done.': 'تم.', 'Refused.': 'مرفوض.', 'The photo could not be read.': 'تعذّرت قراءة الصورة.',
    'NOT SENT: please ask a member of staff.': 'لم يُرسل: يرجى سؤال أحد الموظفين.', 'Sending...': 'جارٍ الإرسال...',
    'No answer yet: trying again. If it is urgent, ask a member of staff.': 'لا إجابة بعد: جارٍ المحاولة مجدداً. إن كان الأمر عاجلاً فاسأل أحد الموظفين.', 'control key': 'مفتاح التحكم',
    // short words and phrases inside longer lines
    'steady': 'ثابت', 'live': 'مباشر', 'Evacuate': 'إخلاء', 'EVACUATING': 'جارٍ إخلاؤها', 'checked in': 'أكّد الحضور', 'min ago': 'دقيقة مضت',
    'min, then the task is sent again': 'دقيقة، ثم تُرسل المهمة مجدداً', 'min resolved': 'دقيقة بعد الإغلاق', 'from': 'من',
    'drafts on (approval needed)': 'المسودات مفعّلة (تتطلب اعتماداً)', 'Signed in as': 'مسجّل باسم', 'signed in': 'سجّل الدخول',
    'not in use (no gate counter sends people in or out of the venue)': 'غير مستخدمة (لا يرسل أي عداد بوابات دخولاً أو خروجاً)',
    'a handover report is written at each': 'يُكتب تقرير تسليم عند كل',
    'only an officer starts it': 'لا يبدؤه إلا ضابط', 'meeting point': 'نقطة التجمع', 'units sent ahead for areas CRITICAL within': 'وحدات تُرسل مسبقاً للمناطق التي ستصبح حرجة خلال',
    'sector cover on': 'تغطية القطاعات مفعّلة', 'at CRITICAL any distance': 'عند الحرج من أي مسافة', 'they return to their posts': 'ثم تعود إلى مواقعها',
    'after it calms': 'بعد أن تهدأ', 'widening every': 'يتسع كل', 'stale after': 'قديمة بعد', 'min without data': 'دقيقة بلا بيانات'
  };
  // the page's own texts with numbers or names in them: [pattern, Arabic with $1, $2 ...]; what the server writes is in
  // i18n-server.js
  var PATTERNS = [
    [/^and (\d+) more under Messages$/, 'و$1 أخرى تحت الرسائل'], [/^Go on as (\S+)$/, 'تابع باسم $1'], [/^Stay as (\S+)$/, 'ابقَ باسم $1'],
    [/^The server is not answering\. The figures below are from (\d\d:\d\d)\.$/, 'الخادم لا يستجيب. الأرقام أدناه من الساعة $1.'],
    [/^NO CONNECTION since (\d\d:\d\d)\. New orders do not reach this phone: listen to the radio\.$/, 'لا يوجد اتصال منذ $1. لا تصل الأوامر الجديدة إلى هذا الهاتف: استمع إلى اللاسلكي.'],
    [/^NOT SENT YET: (.*)\. It is sent as soon as there is a connection\. IF IT IS URGENT USE THE RADIO\.$/, 'لم يُرسل بعد: $1. سيُرسل فور توفر الاتصال. إن كان عاجلاً فاستخدم اللاسلكي.'],
    [/^(\d+) of (\d+) devices online$/, '$1 من $2 أجهزة متصلة'],
    [/^(\d+) critical, (\d+) waiting$/, '$1 حرجة، $2 بالانتظار'],
    [/^of (\d+) on duty$/, 'من $1 في الخدمة'],
    [/^([\d,]+)% of ([\d,]+) capacity(.*)$/, '$1% من سعة $2%3'],
    [/^LIVE (\d\d:\d\d)$/, 'مباشر $1'],
    [/^(I\d+) - (LOW|NORMAL|HIGH|CRITICAL)( - AUTOMATIC)?$/, function (m, P) { return m[1] + ' - ' + P(m[2]) + (m[3] ? ' - تلقائي' : ''); }],
    [/^(WAITING|ASSIGNED|ON SCENE|RESOLVED) - (.+)$/, '%1 - %2'],
    [/^End the evacuation of (.+) only\?$/, 'إنهاء إخلاء $1 فقط؟'], [/^End the evacuation of (.+)\?$/, 'إنهاء إخلاء $1؟'], [/^Dismiss the proposal to evacuate (.+)\?$/, 'تجاهل اقتراح إخلاء $1؟'],
    [/^(I\d+) at (\S+): nobody is sent - decide$/, '$1 في $2: لا يُرسل أحد - قرّر'], [/^NOBODY IS SENT to (\S+)$/, 'لا يُرسل أحد إلى $1'],
    [/^(\S+) is on the way$/, '$1 في الطريق'], [/^(\S+) was sent and has not answered yet$/, 'أُرسلت $1 ولم تُجب بعد'], [/^SOS (I\d+) at (\S+)$/, 'استغاثة $1 في $2'], [/^SOS (I\d+)$/, 'استغاثة $1'],
    [/^(\S+) is there already: (I\d+) at (\S+)$/, '$1 موجودة هناك أصلاً: $2 في $3'],
    [/^(\S+) waits before (\S+)( - decide)?$/, function (m) { return m[1] + ' تنتظر قبل ' + m[2] + (m[3] ? ' - قرّر' : ''); }],
    [/^Send (\S+) in$/, 'أرسل $1 إلى الداخل'], [/^Call (\S+) back$/, 'استدعِ $1 للعودة'], [/^Send (\S+) into (\S+)\?$/, 'إرسال $1 إلى داخل $2؟'],
    [/^marked by (.+) at (.+)$/, 'سجّله $1 في $2'], [/^alarm at (.+)$/, 'إنذار في $1'], [/^Open (.+) again\?$/, 'فتح $1 مجدداً؟'],
    [/^(\d+) phones? silent - call by radio$/, 'هواتف صامتة: $1 - اتصل باللاسلكي'], [/^Phone silent for (\d+) min - call by radio$/, 'الهاتف صامت منذ $1 دقيقة - اتصل باللاسلكي'],
    [/^(.*), no way there\)$/, '$1، لا طريق إليه)'], [/^(EVACUATION|EVACUATION PROPOSED|SOS):$/, '%1:'],
    [/^On watch - (.*)$/, 'في المناوبة - %1'],
    [/^On watch: (.*)$/, 'في المناوبة: %1'],
    [/^Check-in OVERDUE - click to check in$/, 'تأخر تأكيد الحضور - انقر للتأكيد'],
    [/^Officer check-in is OVERDUE: (.*)$/, 'تأخر تأكيد حضور الضابط: %1'],
    [/^No security officer is on watch\.$/, 'لا يوجد ضابط أمن في المناوبة.'],
    [/^checked in (\d+) min ago - OVERDUE$/, 'أكّد الحضور قبل $1 دقيقة - تأخر'],
    [/^checked in (\d+) min ago$/, 'أكّد الحضور قبل $1 دقيقة'],
    [/^(\d+) min$/, '$1 دقيقة'],
    [/^(\d+) min walk$/, '$1 دقيقة مشي'],
    [/^(\d+) people$/, '$1 شخص'],
    [/^(\d+) units$/, '$1 وحدات'],
    [/^missing (\d+) min$/, 'مفقود منذ $1 دقيقة'],
    [/^MISSING (\d+) min$/, 'مفقود منذ $1 دقيقة'],
    [/^(\d+) public messages? to approve$/, '$1 رسائل عامة بانتظار الاعتماد'],
    [/^\(the last time at (\d\d:\d\d)\)$/, '(آخر مرة الساعة $1)'],
    [/^EVACUATION IN PROGRESS: (.*)$/, 'الإخلاء جارٍ: $1'],
    [/^ordered by (.+) at (.+)$/, 'بأمر من $1 في $2'],
    [/^Preview with (.+)\. Nothing has been sent yet\.$/, 'معاينة مع $1. لم يُرسل شيء بعد.'],
    [/^Extend the evacuation to (.+)\?$/, 'توسيع الإخلاء إلى $1؟'],
    [/^Start evacuation of (.+)\?$/, 'بدء إخلاء $1؟'],
    [/^Evacuation PROPOSED for (.+)$/, 'إخلاء مقترح لـ $1'],
    [/^Evacuation proposed for (.+) - decide now$/, 'إخلاء مقترح لـ $1 - قرّر الآن'],
    [/^(\d+) message\(s\) and (\d+) other text\(s\) found as well\.$/, 'عُثر أيضاً على $1 رسائل و$2 نصوص أخرى.'],
    [/^Erase the personal data of (\d+) incident\(s\)\?$/, 'هل تريد مسح البيانات الشخصية من $1 بلاغات؟'],
    [/^Refused: (.*)$/, 'مرفوض: %1'],
    [/^Checked in: (.*)$/, 'تم تأكيد الحضور: $1'],
    [/^~(.+) min$/, '~$1 دقيقة'],
    [/^(-\d+) min$/, '$1 دقيقة'],
    [/^(\d+) of (\d+)$/, '$1 من $2'],
    [/^(\d+) areas$/, '$1 مناطق'],
    [/^Occupancy - last (\d+) minutes?$/, 'الإشغال - آخر $1 دقيقة'],
    [/^([\d.]+) per m\u00B2 \((.*) m\u00B2\)$/, '$1 لكل م\u00B2 ($2 م\u00B2)'],
    [/^Newest (\d+) alerts$/, 'أحدث $1 تنبيهات'],
    [/^(\d\d:\d\d:\d\d) - (.*)$/, '$1 - %2'],
    [/^- search (.*)$/, '- البحث في $1'],
    [/^(.*) - (\d+)% \((\w+)\), ([\d,]+) of ([\d,]+)$/, '$1 - $2% (%3)، $4 من $5'],
    [/^(\d{4}-\d\d-\d\dT[\d:.]+) - (\w+)$/, '$1 - %2'],
    [/^history of (.*)$/, 'سجل $1'],
    [/^(\d+) incidents? waiting for a unit$/, '$1 بلاغات بانتظار وحدة'],
    [/^LOOKOUT (I\d+)$/, 'نشرة بحث $1'],
    [/^\(missing (\d+) min, last seen (\S+)\)$/, '(مفقود منذ $1 دقيقة، شوهد آخر مرة في $2)'],
    [/^(\d+) lost persons? missing$/, 'مفقودون لم يُعثر عليهم: $1'],
    [/^waiting in the (\w+) queue$/, 'بالانتظار في طابور %1'],
    [/^The three busiest areas\. Dashed lines: HIGH (\d+)% and CRITICAL (\d+)%$/, 'أكثر ثلاث مناطق ازدحاماً. الخطوط المتقطعة: مرتفع $1% وحرج $2%'],
    [/^Occupancy of (.*) over the last hour$/, 'إشغال $1 خلال الساعة الأخيرة'],
    [/^Heat index (\d+)\u00B0C - (.*)$/, 'مؤشر الحرارة $1\u00B0م - %2'],
    [/^Heat index (\d+)\u00B0C$/, 'مؤشر الحرارة $1\u00B0م'],
    [/^(-?\d+)\u00B0C, (\d+)% humidity\. Outdoor areas: (.*)$/, '$1\u00B0م، رطوبة $2%. المناطق المكشوفة: %3'],
    [/^Phone battery (\d+)%$/, 'بطارية الهاتف $1%'],
    [/^Device (online|offline)(.*)$/, function (m, P) { return (m[1] === 'online' ? 'الجهاز متصل' : 'الجهاز غير متصل') + P(m[2]); }],
    [/^- last contact (.*)$/, '- آخر اتصال $1'],
    [/^Skills: (.*)$/, function (m, P) { return 'المهارات: ' + m[1].split(', ').map(P).join('\u060C '); }],
    [/^REINFORCING (.*)$/, 'تعزّز $1'],
    [/^returns to (.*)$/, 'تعود إلى $1'],
    [/^(CROWD|TREND) at (\w+)( or TREND)?$/, function (m, P) { return P(m[1]) + ' عند ' + P(m[2]) + (m[3] ? ' أو اتجاه صاعد' : ''); }],
    [/^Automatic dispatch (ON|OFF) - (.*)$/, function (m, P) { return (m[1] === 'ON' ? 'الإرسال التلقائي مفعّل - ' : 'الإرسال التلقائي متوقف - ') + P(m[2]); }],
    [/^(.*?)\. Switching it is logged with your name\.$/, '%1. يُسجَّل التبديل باسمك.'],
    [/^A lookout with the description goes to every unit at once, .* widens every (\d+) min, .*$/, 'تصل نشرة البحث بالأوصاف إلى كل الوحدات فوراً، وتتحقق الوحدات عند المخارج من المغادرين، ويتسع نطاق البحث كل $1 دقيقة، وتُرفع الحالة بعد 15 و30 دقيقة. يُعامل الأطفال ومن يحتاجون إلى رعاية بأولوية حرجة.'],
    [/^Search area \((\d+) min walk, widens every (\d+) min\)$/, 'نطاق البحث ($1 دقيقة مشياً، يتسع كل $2 دقيقة)'],
    [/^Found at (\S+) by (.+)$/, 'عُثر عليه في $1 بواسطة %2'],
    [/^FOUND at (\S+)$/, 'عُثر عليه في $1'],
    [/^by (.+)$/, 'بواسطة %1'],
    [/^Bring to (\S+), check identity with the reporter, then resolve\.$/, 'أحضره إلى $1، وتحقق من هويته مع المُبلّغ، ثم أغلق الحالة.'],
    [/^last seen (\S+) \((.*)\) - (.*)$/, 'شوهد آخر مرة في $1 ($2) - $3'],
    [/^Creates a CRITICAL incident and sends the nearest free units within (\d+) minutes straight away\.$/, 'ينشئ بلاغاً حرجاً ويرسل فوراً أقرب الوحدات المتاحة ضمن $1 دقائق.'],
    [/^#(\d+) drafted (.*) about (.*)$/, '#$1 كُتبت $2 بخصوص $3'],
    [/^Messages? (?:with|to) (\S+)$/, 'رسائل مع $1'],
    [/^Trend: (\w+)\. Leads to: (.*)\.$/, 'الاتجاه: %1. تؤدي إلى: $2.'],
    [/^(.*) - scheduled peak: levels start (\d+) points earlier$/, '%1 - ذروة مجدولة: تبدأ المستويات أبكر بـ $2 نقاط'],
    [/^(.*) - flow held by units next to it$/, '%1 - التدفق موقوف بوحدات مجاورة'],
    [/^(.*) - sensor count doubtful: (.*)$/, '%1 - عدد الحساس مشكوك فيه: %2'],
    [/^(.*) - no sensor data: the count may be out of date$/, '%1 - لا بيانات من الحساس: قد يكون العدد قديماً'],
    [/^(\S+) -> (\S+): ([\d,]+) people, out in about (.*) min$/, 'من $1 إلى $2: $3 شخصاً، يخرجون خلال نحو $4 دقيقة'],
    [/^([\d,]+) people on site - (\d+) HIGH, (\d+) CRITICAL$/, '$1 شخصاً في الموقع - $2 مرتفعة، $3 حرجة'],
    [/^(\d+) change\(s\)\. The venue file gets new pos: lines .*$/, '$1 تغييرات. يحصل ملف الموقع على أسطر pos: جديدة (وأسطر area: للمناطق الجديدة)، ويبقى كل ما عداها كما هو.'],
    [/^Officer: (.*?)( - check-in OVERDUE)?$/, function (m, P) { return 'الضابط: ' + P(m[1]) + (m[2] ? ' - تأخر تأكيد الحضور' : ''); }],
    [/^No sites yet\. Add them on the server: (.*)$/, 'لا مواقع بعد. أضفها على الخادم: $1'],
    [/^Type this code on the scout phone of (\S+)\..*$/, 'اكتب هذا الرمز على هاتف كشاف الوحدة $1. وهو يحل محل رمزها السابق.'],
    [/^Give this code to (\S+) in person or by phone\. .* It works once, for (\d+) minutes\.$/, 'أعطِ هذا الرمز لـ $1 شخصياً أو هاتفياً. يختار في صفحة الدخول "نسيت كلمة المرور؟" ويعيّن به كلمة مرور جديدة. يعمل مرة واحدة خلال $2 دقيقة.'],
    [/^There is already an area (\S+)\.$/, 'توجد منطقة باسم $1 بالفعل.'],
    [/^Nothing called "(.*)"\.$/, 'لا شيء باسم "$1".'],
    [/^Audit log changed: (.*)$/, 'تغيّر سجل التدقيق: $1'],
    [/^(I\d+) (.+) at (\S+)$/, '$1 %2 في $3'],
    // general patterns last, so the more exact ones above win
    [/^Officer (.+)$/, 'الضابط $1'],
    [/^Unit (.+)$/, 'الوحدة $1'],
    [/^(.*) at (\d+)%$/, '$1 عند $2%'],
    [/^(\d+) automatic dispatch(?:es)? awaiting review$/, '$1 إرسال تلقائي بانتظار المراجعة'],
    [/^CrowdWatch \/ (.*) \/ ([^/]+)$/, 'CrowdWatch / $1 / %2'],
    [/^Rule: send (.*?)\.? Switching it is logged with your name\.$/, 'القاعدة: إرسال وحدة عند %1. يُسجَّل التبديل باسمك.'],
    [/^Rule: send (.*)$/, 'القاعدة: إرسال وحدة عند %1'],
    [/^MODERATE from (\d+)%, HIGH from (\d+)%, CRITICAL from (\d+)%$/, 'متوسط من $1%، مرتفع من $2%، حرج من $3%'],
    [/^Switching it is logged with your name\.$/, 'يُسجَّل التبديل باسمك.'],
    [/^(\d+) people a minute$/, '$1 شخص في الدقيقة'],
    [/^([+-]\d+%?)$/, '$1']
  ];
  var server = window.cwServer || { words: {}, sentences: [] };
  var phrases = Object.keys(AR).filter(function (k) { return k.indexOf(' ') > 0 && k.length >= 7; }).sort(function (a, b) { return b.length - a.length; });
  var SKIP = { SCRIPT: 1, STYLE: 1, TEXTAREA: 1, CODE: 1, PRE: 1 };
  var ATTRS = ['placeholder', 'title', 'aria-label'];
  var origText = new WeakMap(), origAttr = new WeakMap();
  var lang = 'en';
  try { lang = localStorage.getItem('cw.lang') || 'en'; } catch (e) { /* private window */ }

  function own(o, k) { return Object.prototype.hasOwnProperty.call(o, k) ? o[k] : null; }
  // $1 stays as it is, %1 is looked up itself
  function fill(list, t) {
    for (var k = 0; k < list.length; k++) {
      var m = list[k][0].exec(t), r = list[k][1];
      if (m) return typeof r === 'function' ? r(m, part) : r.replace(/([$%])(\d)/g, function (x, how, n) { return how === '$' ? m[n] || '' : part(m[n]); });
    }
    return null;
  }
  // a text known as it is, or a sentence written by the server
  function known(t) { return own(AR, t) || own(server.words, t) || fill(server.sentences, t); }
  // a part of a sentence: a word, a reason or the sentences that follow, with the punctuation before it
  function part(s) {
    if (!s) return '';
    var m = /^([\s.,;:()-]*)([\s\S]*?)(\s*)$/.exec(s), whole = s.trim();
    var t = m[2] && (known(m[2]) || fill(PATTERNS, m[2]));
    if (!t && whole !== m[2] && (t = known(whole) || fill(PATTERNS, whole))) return s.replace(whole, function () { return t; });
    return m[1].replace(/;/g, '\u061B').replace(/,/g, '\u060C') + (t || m[2]) + m[3];
  }
  // the page draws the same texts every few seconds
  var seen = new Map();
  function translate(s, sentences) {
    if (s == null) return null;
    var key = (sentences ? '1' : '0') + s;
    if (seen.has(key)) return seen.get(key);
    if (seen.size > 3000) seen.clear();
    var t = lookUp(s, sentences);
    seen.set(key, t);
    return t;
  }
  // what the server has put in the place of something erased, in a sentence or alone
  var GONE = { '[erased on resolve]': '[حُذف عند الإغلاق]', '(erased on request)': '(حُذف بناءً على طلب)', '(note erased)': '(حُذفت الملاحظة)' };
  function gone(s) { Object.keys(GONE).forEach(function (g) { s = s.split(g).join(GONE[g]); }); return s; }
  function lookUp(s, sentences) {
    var t = s.trim();
    if (!t) return null;
    var out = known(t) || fill(PATTERNS, t);
    if (out == null && gone(t) !== t) out = t;
    if (out != null) return s.replace(t, function () { return gone(out); });
    if (sentences || !/[A-Za-z]{3}/.test(t)) return null;
    // the page's own lines put together from pieces: the pieces that are known
    var hit = false;
    out = t;
    for (var p = 0; p < phrases.length; p++) {
      if (out.indexOf(phrases[p]) >= 0) { out = out.split(phrases[p]).join(AR[phrases[p]]); hit = true; }
    }
    return hit ? s.replace(t, function () { return out; }) : null;
  }
  // 'no-i18n': what people typed, never changed. 'srv': what the server wrote, translated as a whole sentence or not at
  // all, because it repeats what people typed.
  function how(el) {
    for (; el && el !== document.body; el = el.parentElement) {
      var c = el.classList;
      if (SKIP[el.tagName] || (c && (c.contains('mono') || c.contains('no-i18n')))) return 'skip';
      if (c && c.contains('srv')) return 'srv';
    }
    return '';
  }
  function doText(n) {
    var mode = how(n.parentElement), whole = mode === 'srv';
    if (mode === 'skip') return;
    var o = origText.has(n) ? origText.get(n) : n.nodeValue;
    if (lang !== 'ar') { if (origText.has(n) && n.nodeValue !== o) n.nodeValue = o; return; }
    if (origText.has(n) && n.nodeValue !== translate(o, whole)) o = n.nodeValue;   // the page changed the text since
    var t = translate(o, whole);
    if (t != null && t !== n.nodeValue) { origText.set(n, o); n.nodeValue = t; }
  }
  function doAttrs(el) {
    var saved = origAttr.get(el) || {};
    ATTRS.forEach(function (a) {
      if (!el.hasAttribute(a)) return;
      var cur = el.getAttribute(a), o = saved[a] != null ? saved[a] : cur;
      if (lang !== 'ar') { if (saved[a] != null && cur !== o) el.setAttribute(a, o); return; }
      if (saved[a] != null && cur !== o && cur !== translate(o)) o = cur;   // the page changed it since
      var t = translate(o);
      if (t != null) { saved[a] = o; if (cur !== t) el.setAttribute(a, t); }
    });
    origAttr.set(el, saved);
  }
  function walk(root) {
    if (!root) return;
    if (root.nodeType === 3) { doText(root); return; }
    if (root.nodeType !== 1 || SKIP[root.tagName]) return;
    doAttrs(root);
    var w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT, null);
    for (var n = w.nextNode(); n; n = w.nextNode()) { if (n.nodeType === 3) doText(n); else doAttrs(n); }
  }
  var busy = false;
  var observer = new MutationObserver(function (list) {
    if (lang !== 'ar' || busy) return;
    busy = true;
    try {
      list.forEach(function (m) {
        if (m.type === 'characterData') doText(m.target);
        else if (m.type === 'attributes') doAttrs(m.target);
        else m.addedNodes.forEach(walk);
      });
      observer.takeRecords();   // drop the records of our own changes, or they would be handled again
    } finally { busy = false; }
  });
  function set(l) {
    lang = l === 'ar' ? 'ar' : 'en';
    try { localStorage.setItem('cw.lang', lang); } catch (e) { /* private window */ }
    document.documentElement.lang = lang;
    document.documentElement.dir = lang === 'ar' ? 'rtl' : 'ltr';
    busy = true;
    try { walk(document.body); observer.takeRecords(); } finally { busy = false; }
    document.querySelectorAll('[data-lang-btn]').forEach(function (b) { b.textContent = lang === 'ar' ? 'English' : 'العربية'; });
    try { document.dispatchEvent(new Event('cwlang')); } catch (e) { /* very old browser */ }
  }
  /** Translates one string for scripts (prompts and confirms). */
  window.cwT = function (s, sentences) { if (lang !== 'ar') return s; var t = translate(s, sentences); return t == null ? s : t; };
  window.cwLang = { get: function () { return lang; }, set: set, toggle: function () { set(lang === 'ar' ? 'en' : 'ar'); } };
  function init() {
    observer.observe(document.body, { childList: true, subtree: true, characterData: true, attributes: true, attributeFilter: ATTRS });
    document.addEventListener('click', function (e) { if (e.target.closest && e.target.closest('[data-lang-btn]')) window.cwLang.toggle(); });
    set(lang);
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init); else init();
})();
